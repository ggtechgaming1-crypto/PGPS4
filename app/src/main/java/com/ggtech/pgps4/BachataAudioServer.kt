package com.ggtech.pgps4

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

class BachataAudioServer(private val socketFile: File) {
    companion object {
        private const val MIX_SAMPLE_RATE = 48000
        private const val MIX_CHANNELS = 2
        private const val MIX_FRAMES = 512
        private const val STREAM_RING_FRAMES = 6144 // 128ms per port at 48kHz
        private const val IDLE_PAUSE_MS = 3000L
    }

    private val running = AtomicBoolean(false)
    private var bindSocket: LocalSocket? = null
    private var serverSocket: LocalServerSocket? = null
    private val clients = CopyOnWriteArrayList<LocalSocket>()
    private val streams = CopyOnWriteArrayList<MixerStream>()
    private val nextClientId = AtomicInteger(1)
    private val mixerLock = ReentrantLock()
    private val mixerCond = mixerLock.newCondition()
    @Volatile private var logSink: (String) -> Unit = {}

    private class MixerStream(val id: Int) {
        private val lock = ReentrantLock()
        private val spaceCond = lock.newCondition()
        private val drainCond = lock.newCondition()
        private val ring = ShortArray(STREAM_RING_FRAMES * MIX_CHANNELS)
        private var readPos = 0
        private var writePos = 0
        private var countFrames = 0
        @Volatile private var paused = false
        @Volatile private var writtenInputFrames = 0

        fun reset(pausedState: Boolean) {
            lock.withLock {
                readPos = 0
                writePos = 0
                countFrames = 0
                paused = pausedState
                writtenInputFrames = 0
                spaceCond.signalAll()
                drainCond.signalAll()
            }
        }

        fun setPaused(state: Boolean) {
            lock.withLock {
                paused = state
                spaceCond.signalAll()
            }
        }

        fun pointerFrames(): Int = writtenInputFrames

        fun hasData(): Boolean = lock.withLock { !paused && countFrames > 0 }

        fun drain(maxWaitMs: Long) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs)
            lock.withLock {
                while (!paused && countFrames > 0) {
                    val rem = deadline - System.nanoTime()
                    if (rem <= 0L) break
                    try {
                        drainCond.awaitNanos(rem)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }

        fun pushStereo(stereoShorts: ShortArray, inputFrames: Int, isRunning: () -> Boolean) {
            val totalFrames = stereoShorts.size / MIX_CHANNELS
            if (totalFrames <= 0) return
            var srcFrame = 0
            while (srcFrame < totalFrames && isRunning()) {
                val chunk = minOf(totalFrames - srcFrame, STREAM_RING_FRAMES)
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(120L)
                lock.withLock {
                    while ((STREAM_RING_FRAMES - countFrames) < chunk && isRunning()) {
                        if (paused) break
                        val rem = deadline - System.nanoTime()
                        if (rem <= 0L) {
                            val need = chunk - (STREAM_RING_FRAMES - countFrames)
                            val drop = minOf(need, countFrames)
                            readPos = (readPos + drop) % STREAM_RING_FRAMES
                            countFrames -= drop
                            break
                        }
                        try {
                            spaceCond.awaitNanos(rem)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                    if (!isRunning()) return
                    val free = STREAM_RING_FRAMES - countFrames
                    if (free < chunk) {
                        val drop = minOf(chunk - free, countFrames)
                        readPos = (readPos + drop) % STREAM_RING_FRAMES
                        countFrames -= drop
                    }
                    var remaining = chunk
                    var curSrc = srcFrame
                    while (remaining > 0) {
                        val run = minOf(remaining, STREAM_RING_FRAMES - writePos)
                        System.arraycopy(
                            stereoShorts,
                            curSrc * MIX_CHANNELS,
                            ring,
                            writePos * MIX_CHANNELS,
                            run * MIX_CHANNELS
                        )
                        writePos = (writePos + run) % STREAM_RING_FRAMES
                        curSrc += run
                        remaining -= run
                    }
                    countFrames += chunk
                }
                srcFrame += chunk
            }
            writtenInputFrames += inputFrames
        }

        fun pullAndMix(accum: IntArray, maxFrames: Int): Int {
            lock.withLock {
                if (paused || countFrames <= 0) return 0
                val take = minOf(maxFrames, countFrames)
                var remaining = take
                var dstIdx = 0
                while (remaining > 0) {
                    val run = minOf(remaining, STREAM_RING_FRAMES - readPos)
                    val srcBase = readPos * MIX_CHANNELS
                    val samples = run * MIX_CHANNELS
                    for (i in 0 until samples) {
                        accum[dstIdx + i] += ring[srcBase + i].toInt()
                    }
                    readPos = (readPos + run) % STREAM_RING_FRAMES
                    dstIdx += samples
                    remaining -= run
                }
                countFrames -= take
                spaceCond.signalAll()
                if (countFrames == 0) drainCond.signalAll()
                return take
            }
        }
    }

    private fun wakeMixer() {
        mixerLock.withLock {
            mixerCond.signalAll()
        }
    }

    fun start(onLog: (String) -> Unit = {}) {
        stop()
        logSink = onLog
        try {
            socketFile.parentFile?.mkdirs()
            if (socketFile.exists()) socketFile.delete()
            val local = LocalSocket(LocalSocket.SOCKET_STREAM)
            local.bind(LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            val server = LocalServerSocket(local.fileDescriptor)
            bindSocket = local
            serverSocket = server
            running.set(true)

            Thread({ runMasterMixer() }, "GGPS4-AudioMixer").apply {
                priority = Thread.MAX_PRIORITY - 1
                start()
            }

            Thread({
                while (running.get()) {
                    try {
                        val client = server.accept() ?: break
                        clients.add(client)
                        val cid = nextClientId.getAndIncrement()
                        logSink("[GGPS4-AUDIO] Client #$cid connected to ${socketFile.name}")
                        Thread({ handleClient(client, cid) }, "GGPS4-AudioClient-$cid").start()
                    } catch (_: Exception) {
                        break
                    }
                }
            }, "GGPS4-AudioServer").start()

            logSink("[GGPS4-AUDIO] Listening on ${socketFile.absolutePath} (48kHz Stereo MasterMixer)")
        } catch (e: Exception) {
            logSink("[GGPS4-AUDIO] Failed to start: ${e.message}")
        }
    }

    private fun buildMasterAudioTrack(): AudioTrack? {
        return try {
            val frameBytes = MIX_CHANNELS * 2
            val minBuf = AudioTrack.getMinBufferSize(
                MIX_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(frameBytes * MIX_FRAMES * 2)
            val targetBuf = maxOf(minBuf * 2, frameBytes * MIX_FRAMES * 6) // ~64ms-96ms stable stream
            val bufBytes = ((targetBuf + frameBytes - 1) / frameBytes) * frameBytes

            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(MIX_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= 26) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
            }
            val t = builder.build()
            if (t.state == AudioTrack.STATE_INITIALIZED) {
                t.play()
                logSink("[GGPS4-AUDIO] Master AudioTrack ready (48000Hz Stereo S16LE, buf=$bufBytes)")
                t
            } else {
                try { t.release() } catch (_: Exception) {}
                null
            }
        } catch (e: Exception) {
            logSink("[GGPS4-AUDIO] Master AudioTrack build failed: ${e.message}")
            null
        }
    }

    private fun runMasterMixer() {
        var track: AudioTrack? = null
        val accum = IntArray(MIX_FRAMES * MIX_CHANNELS)
        val outShorts = ShortArray(MIX_FRAMES * MIX_CHANNELS)
        var lastSoundMs = 0L

        try {
            while (running.get()) {
                val hasReady = streams.any { it.hasData() }
                val nowMs = System.currentTimeMillis()
                if (!hasReady && (track == null || (nowMs - lastSoundMs) > IDLE_PAUSE_MS)) {
                    if (track != null && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        try { track.pause() } catch (_: Exception) {}
                    }
                    mixerLock.withLock {
                        if (running.get() && streams.none { it.hasData() }) {
                            try {
                                mixerCond.await(50L, TimeUnit.MILLISECONDS)
                            } catch (_: InterruptedException) {}
                        }
                    }
                    continue
                }

                if (track == null) {
                    track = buildMasterAudioTrack()
                    if (track == null) {
                        try { Thread.sleep(50L) } catch (_: InterruptedException) {}
                        continue
                    }
                }
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    try { track.play() } catch (_: Exception) {}
                }

                accum.fill(0)
                var mixedMaxFrames = 0
                for (s in streams) {
                    val pulled = s.pullAndMix(accum, MIX_FRAMES)
                    if (pulled > mixedMaxFrames) mixedMaxFrames = pulled
                }

                if (mixedMaxFrames > 0) {
                    lastSoundMs = nowMs
                    for (i in 0 until outShorts.size) {
                        val v = accum[i]
                        outShorts[i] = when {
                            v > 32767 -> 32767
                            v < -32768 -> -32768
                            else -> v
                        }.toShort()
                    }
                } else {
                    outShorts.fill(0)
                }

                var offset = 0
                var failed = false
                while (offset < outShorts.size && running.get()) {
                    val cur = track
                    if (cur == null) {
                        failed = true
                        break
                    }
                    val w = cur.write(outShorts, offset, outShorts.size - offset, AudioTrack.WRITE_BLOCKING)
                    if (w <= 0) {
                        logSink("[GGPS4-AUDIO] Master write err=$w, rebuilding AudioTrack")
                        try { cur.stop(); cur.release() } catch (_: Exception) {}
                        val rebuilt = buildMasterAudioTrack()
                        track = rebuilt
                        if (rebuilt == null) {
                            failed = true
                            break
                        }
                        val retry = rebuilt.write(outShorts, offset, outShorts.size - offset, AudioTrack.WRITE_BLOCKING)
                        if (retry <= 0) {
                            failed = true
                            break
                        }
                        offset += retry
                    } else {
                        offset += w
                    }
                }
                if (failed) {
                    try { Thread.sleep(20L) } catch (_: InterruptedException) {}
                }
            }
        } finally {
            try { track?.stop(); track?.release() } catch (_: Exception) {}
        }
    }

    private fun decodeToStereoShorts(payload: ByteArray, inCh: Int, sampleType: Int): ShortArray {
        val bps = when (sampleType) {
            0 -> 1
            1, 2 -> 2
            3, 4 -> 4
            else -> 2
        }
        val frameBytes = inCh * bps
        val frames = payload.size / frameBytes
        if (frames <= 0) return ShortArray(0)

        // Fast path: 2ch S16LE (most common from BachataPortBackend)
        if (inCh == 2 && sampleType == 1) {
            val out = ShortArray(frames * 2)
            ByteBuffer.wrap(payload, 0, frames * 4).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
            return out
        }

        val out = ShortArray(frames * 2)
        val order = if (sampleType == 2 || sampleType == 4) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        val buf = ByteBuffer.wrap(payload, 0, frames * frameBytes).order(order)
        val chVals = FloatArray(inCh)

        fun readSample(): Float = when (sampleType) {
            0 -> (((buf.get().toInt() and 0xFF) - 128) shl 8).toFloat()
            1, 2 -> buf.short.toFloat()
            3, 4 -> (buf.float.coerceIn(-1f, 1f)) * 32767f
            else -> buf.short.toFloat()
        }

        var d = 0
        for (f in 0 until frames) {
            for (c in 0 until inCh) chVals[c] = readSample()
            val lVal: Float
            val rVal: Float
            when (inCh) {
                1 -> {
                    lVal = chVals[0]
                    rVal = chVals[0]
                }
                2 -> {
                    lVal = chVals[0]
                    rVal = chVals[1]
                }
                4 -> {
                    lVal = chVals[0] + 0.707f * chVals[2]
                    rVal = chVals[1] + 0.707f * chVals[3]
                }
                6 -> {
                    lVal = chVals[0] + 0.707f * chVals[2] + 0.5f * chVals[3] + 0.707f * chVals[4]
                    rVal = chVals[1] + 0.707f * chVals[2] + 0.5f * chVals[3] + 0.707f * chVals[5]
                }
                8 -> {
                    lVal = chVals[0] + 0.707f * chVals[2] + 0.5f * chVals[3] + 0.6f * chVals[4] + 0.6f * chVals[6]
                    rVal = chVals[1] + 0.707f * chVals[2] + 0.5f * chVals[3] + 0.6f * chVals[5] + 0.6f * chVals[7]
                }
                else -> {
                    lVal = chVals[0]
                    rVal = if (inCh > 1) chVals[1] else chVals[0]
                }
            }
            out[d] = lVal.toInt().coerceIn(-32768, 32767).toShort()
            out[d + 1] = rVal.toInt().coerceIn(-32768, 32767).toShort()
            d += 2
        }
        return out
    }

    private fun resampleStereo(src: ShortArray, srcRate: Int): ShortArray {
        val inFrames = src.size / 2
        if (inFrames <= 1 || srcRate == MIX_SAMPLE_RATE || srcRate <= 0) return src
        val outFrames = ((inFrames.toLong() * MIX_SAMPLE_RATE) / srcRate).toInt().coerceAtLeast(1)
        val out = ShortArray(outFrames * 2)
        val step = srcRate.toDouble() / MIX_SAMPLE_RATE.toDouble()
        for (i in 0 until outFrames) {
            val pos = i * step
            val idx0 = pos.toInt().coerceIn(0, inFrames - 1)
            val idx1 = (idx0 + 1).coerceAtMost(inFrames - 1)
            val frac = (pos - idx0).toFloat()
            val inv = 1f - frac
            val s0L = src[idx0 * 2].toFloat()
            val s1L = src[idx1 * 2].toFloat()
            val s0R = src[idx0 * 2 + 1].toFloat()
            val s1R = src[idx1 * 2 + 1].toFloat()
            out[i * 2] = (s0L * inv + s1L * frac).toInt().coerceIn(-32768, 32767).toShort()
            out[i * 2 + 1] = (s0R * inv + s1R * frac).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    private fun handleClient(client: LocalSocket, cid: Int) {
        val stream = MixerStream(cid)
        streams.add(stream)

        var activeSampleType = 1
        var activeInChannels = 2
        var activeSampleRate = MIX_SAMPLE_RATE
        var loggedFirstWrite = false
        var loggedNonZero = false
        val replyBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)

        fun sendIntReply(value: Int) {
            replyBuf.clear()
            replyBuf.putInt(value)
            client.outputStream.write(replyBuf.array(), 0, 4)
            client.outputStream.flush()
        }

        try {
            val input = DataInputStream(client.inputStream)
            val hdrBytes = ByteArray(5)
            while (running.get()) {
                input.readFully(hdrBytes)
                val hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN)
                val code = hdr.get().toInt() and 0xFF
                val size = hdr.int
                if (size < 0 || size > 4 * 1024 * 1024) break
                val payloadBytes = if (size > 0) {
                    ByteArray(size).also { input.readFully(it) }
                } else null

                when (code) {
                    0 -> { // CLOSE: release buffer but keep socket open for reuse
                        stream.reset(pausedState = true)
                        loggedFirstWrite = false
                        loggedNonZero = false
                        logSink("[GGPS4-AUDIO] #$cid CLOSE (kept socket open)")
                    }
                    1 -> { // START
                        stream.setPaused(false)
                        wakeMixer()
                    }
                    2 -> { // STOP
                        stream.reset(pausedState = true)
                    }
                    3 -> { // PAUSE
                        stream.setPaused(true)
                    }
                    4 -> { // PREPARE (channels:u8, sampleType:u8, sampleRate:u32 LE, bufferFrames:u32 LE)
                        val prepBytes = if (payloadBytes != null && payloadBytes.size >= 10) {
                            payloadBytes
                        } else {
                            ByteArray(10).also { input.readFully(it) }
                        }
                        val payload = ByteBuffer.wrap(prepBytes).order(ByteOrder.LITTLE_ENDIAN)
                        val rawCh = (payload.get().toInt() and 0xFF).coerceIn(1, 8)
                        val sampleType = payload.get().toInt() and 0xFF
                        val sampleRate = payload.int.coerceIn(8000, 192000)
                        val reqFrames = payload.int.coerceAtLeast(256)

                        activeInChannels = rawCh
                        activeSampleType = sampleType
                        activeSampleRate = sampleRate
                        loggedFirstWrite = false
                        loggedNonZero = false
                        stream.reset(pausedState = false)
                        wakeMixer()
                        logSink("[GGPS4-AUDIO] #$cid Prepared rate=$sampleRate inCh=$rawCh type=$sampleType frames=$reqFrames -> MasterMixer")
                    }
                    5 -> { // WRITE PCM
                        if (payloadBytes != null && payloadBytes.isNotEmpty()) {
                            val stereo = decodeToStereoShorts(payloadBytes, activeInChannels, activeSampleType)
                            if (stereo.isNotEmpty()) {
                                val inFrames = stereo.size / 2
                                val resampled = if (activeSampleRate != MIX_SAMPLE_RATE) {
                                    resampleStereo(stereo, activeSampleRate)
                                } else {
                                    stereo
                                }
                                if (!loggedFirstWrite || !loggedNonZero) {
                                    var peak = 0
                                    for (s in resampled) {
                                        val a = abs(s.toInt())
                                        if (a > peak) peak = a
                                    }
                                    if (!loggedFirstWrite) {
                                        loggedFirstWrite = true
                                        logSink("[GGPS4-AUDIO] #$cid First PCM (${payloadBytes.size}B, inCh=$activeInChannels, rate=$activeSampleRate, peak=$peak)")
                                    }
                                    if (!loggedNonZero && peak > 0) {
                                        loggedNonZero = true
                                        logSink("[GGPS4-AUDIO] #$cid Active audible signal confirmed (peak=$peak)")
                                    }
                                }
                                stream.setPaused(false)
                                stream.pushStereo(resampled, inFrames) { running.get() }
                                wakeMixer()
                            }
                        }
                    }
                    6 -> { // DRAIN
                        stream.drain(150L)
                    }
                    7 -> { // POINTER -> 4-byte LE frame count
                        sendIntReply(stream.pointerFrames())
                    }
                    8 -> { // MIN_BUFFER_SIZE -> 4-byte LE bytes
                        val minBytes = if (payloadBytes != null && payloadBytes.size >= 6) {
                            payloadBytes
                        } else {
                            ByteArray(6).also { input.readFully(it) }
                        }
                        val p = ByteBuffer.wrap(minBytes).order(ByteOrder.LITTLE_ENDIAN)
                        val ch = (p.get().toInt() and 0xFF).coerceIn(1, 8)
                        val st = p.get().toInt() and 0xFF
                        val sr = p.int.coerceIn(8000, 192000)
                        val bps = when (st) {
                            0 -> 1
                            1, 2 -> 2
                            3, 4 -> 4
                            else -> 2
                        }
                        val frameBytes = ch * bps
                        val rawFrames = ((sr * 16) / 1000).coerceAtLeast(256)
                        val alignedFrames = ((rawFrames + 255) / 256) * 256
                        sendIntReply(alignedFrames * frameBytes)
                    }
                }
            }
        } catch (_: EOFException) {
            // Normal socket close by native runtime
        } catch (e: Exception) {
            if (running.get()) {
                logSink("[GGPS4-AUDIO] #$cid Client ended: ${e.message}")
            }
        } finally {
            streams.remove(stream)
            stream.reset(pausedState = true)
            try { client.close() } catch (_: Exception) {}
            clients.remove(client)
        }
    }

    fun stop() {
        running.set(false)
        wakeMixer()
        for (s in streams) s.reset(pausedState = true)
        streams.clear()
        for (c in clients) {
            try { c.close() } catch (_: Exception) {}
        }
        clients.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        try { bindSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        bindSocket = null
        try { if (socketFile.exists()) socketFile.delete() } catch (_: Exception) {}
    }
}
