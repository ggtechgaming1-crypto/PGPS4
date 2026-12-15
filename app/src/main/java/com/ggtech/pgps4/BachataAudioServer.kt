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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class BachataAudioServer(private val socketFile: File) {
    private val running = AtomicBoolean(false)
    private var bindSocket: LocalSocket? = null
    private var serverSocket: LocalServerSocket? = null
    private val clients = CopyOnWriteArrayList<LocalSocket>()
    private val nextClientId = AtomicInteger(1)
    @Volatile private var logSink: (String) -> Unit = {}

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
            logSink("[GGPS4-AUDIO] Listening on ${socketFile.absolutePath} (Zero-Alloc Direct AudioTrack)")
        } catch (e: Exception) {
            logSink("[GGPS4-AUDIO] Failed to start: ${e.message}")
        }
    }

    private fun buildAudioTrack(sampleRate: Int, outChMask: Int, encoding: Int, bufBytes: Int): AudioTrack? {
        return try {
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(sampleRate)
                        .setChannelMask(outChMask)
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
                t
            } else {
                try { t.release() } catch (_: Exception) {}
                null
            }
        } catch (e: Exception) {
            logSink("[GGPS4-AUDIO] AudioTrack build failed (rate=$sampleRate enc=$encoding): ${e.message}")
            null
        }
    }

    private fun downmixFloatToStereo(src: FloatArray, count: Int, inCh: Int, dst: FloatArray): Int {
        val frames = count / inCh
        if (frames <= 0) return 0
        var s = 0
        var d = 0
        when (inCh) {
            8 -> {
                for (f in 0 until frames) {
                    val fl = src[s]; val fr = src[s + 1]; val fc = src[s + 2]; val lfe = src[s + 3]
                    val bl = src[s + 4]; val br = src[s + 5]; val sl = src[s + 6]; val sr = src[s + 7]
                    dst[d] = (fl + 0.707f * fc + 0.5f * lfe + 0.6f * bl + 0.6f * sl).coerceIn(-1f, 1f)
                    dst[d + 1] = (fr + 0.707f * fc + 0.5f * lfe + 0.6f * br + 0.6f * sr).coerceIn(-1f, 1f)
                    s += 8; d += 2
                }
            }
            6 -> {
                for (f in 0 until frames) {
                    val fl = src[s]; val fr = src[s + 1]; val fc = src[s + 2]; val lfe = src[s + 3]
                    val bl = src[s + 4]; val br = src[s + 5]
                    dst[d] = (fl + 0.707f * fc + 0.5f * lfe + 0.707f * bl).coerceIn(-1f, 1f)
                    dst[d + 1] = (fr + 0.707f * fc + 0.5f * lfe + 0.707f * br).coerceIn(-1f, 1f)
                    s += 6; d += 2
                }
            }
            4 -> {
                for (f in 0 until frames) {
                    val fl = src[s]; val fr = src[s + 1]; val bl = src[s + 2]; val br = src[s + 3]
                    dst[d] = (fl + 0.707f * bl).coerceIn(-1f, 1f)
                    dst[d + 1] = (fr + 0.707f * br).coerceIn(-1f, 1f)
                    s += 4; d += 2
                }
            }
            else -> {
                for (f in 0 until frames) {
                    dst[d] = src[s].coerceIn(-1f, 1f)
                    dst[d + 1] = src[s + 1].coerceIn(-1f, 1f)
                    s += inCh; d += 2
                }
            }
        }
        return frames * 2
    }

    private fun downmixPcm16ToStereo(
        src: ByteArray,
        len: Int,
        inCh: Int,
        bigEndian: Boolean,
        dst: ByteArray
    ): Int {
        val frameBytes = inCh * 2
        val frames = len / frameBytes
        if (frames <= 0) return 0
        val inBuf = ByteBuffer.wrap(src, 0, frames * frameBytes)
            .order(if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
        val outBuf = ByteBuffer.wrap(dst, 0, frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until frames) {
            val lVal: Float
            val rVal: Float
            when (inCh) {
                8 -> {
                    val fl = inBuf.short.toFloat(); val fr = inBuf.short.toFloat()
                    val fc = inBuf.short.toFloat(); val lfe = inBuf.short.toFloat()
                    val bl = inBuf.short.toFloat(); val br = inBuf.short.toFloat()
                    val sl = inBuf.short.toFloat(); val sr = inBuf.short.toFloat()
                    lVal = fl + 0.707f * fc + 0.5f * lfe + 0.6f * bl + 0.6f * sl
                    rVal = fr + 0.707f * fc + 0.5f * lfe + 0.6f * br + 0.6f * sr
                }
                6 -> {
                    val fl = inBuf.short.toFloat(); val fr = inBuf.short.toFloat()
                    val fc = inBuf.short.toFloat(); val lfe = inBuf.short.toFloat()
                    val bl = inBuf.short.toFloat(); val br = inBuf.short.toFloat()
                    lVal = fl + 0.707f * fc + 0.5f * lfe + 0.707f * bl
                    rVal = fr + 0.707f * fc + 0.5f * lfe + 0.707f * br
                }
                4 -> {
                    val fl = inBuf.short.toFloat(); val fr = inBuf.short.toFloat()
                    val bl = inBuf.short.toFloat(); val br = inBuf.short.toFloat()
                    lVal = fl + 0.707f * bl
                    rVal = fr + 0.707f * br
                }
                else -> {
                    lVal = inBuf.short.toFloat()
                    rVal = inBuf.short.toFloat()
                    for (skip in 2 until inCh) inBuf.short
                }
            }
            outBuf.putShort(lVal.toInt().coerceIn(-32768, 32767).toShort())
            outBuf.putShort(rVal.toInt().coerceIn(-32768, 32767).toShort())
        }
        return frames * 4
    }

    private fun handleClient(client: LocalSocket, cid: Int) {
        var track: AudioTrack? = null
        var activeSampleType = 1
        var activeInChannels = 2
        var activeInFrameBytes = 4
        var activeSampleRate = 48000
        var activeOutChMask = AudioFormat.CHANNEL_OUT_STEREO
        var activeEncoding = AudioFormat.ENCODING_PCM_16BIT
        var activeBufBytes = 0
        var writtenFrames = 0
        var prevUnderruns = 0
        var loggedFirstWrite = false
        var loggedNonZero = false

        // Reusable per-client buffers -> zero heap allocations on hot audio write path
        var payloadBuf = ByteArray(8192)
        var downmixBytes = ByteArray(4096)
        var floatInBuf = FloatArray(2048)
        var floatOutBuf = FloatArray(1024)
        val hdrBytes = ByteArray(5)
        val prepFallback = ByteArray(10)
        val minBufFallback = ByteArray(6)
        val replyBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)

        fun sendIntReply(value: Int) {
            replyBuf.clear()
            replyBuf.putInt(value)
            client.outputStream.write(replyBuf.array(), 0, 4)
            client.outputStream.flush()
        }

        fun checkUnderrunAndGrow(cur: AudioTrack) {
            if (Build.VERSION.SDK_INT >= 24) {
                try {
                    val u = cur.underrunCount
                    if (u > prevUnderruns) {
                        prevUnderruns = u
                        val curFrames = cur.bufferSizeInFrames
                        val capFrames = cur.bufferCapacityInFrames
                        if (curFrames < capFrames) {
                            cur.setBufferSizeInFrames((curFrames + 512).coerceAtMost(capFrames))
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        fun ensureTrack(): AudioTrack? {
            if (activeBufBytes <= 0) return null
            val existing = track
            if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
                if (existing.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    try { existing.play() } catch (_: Exception) {}
                }
                return existing
            }
            val built = buildAudioTrack(activeSampleRate, activeOutChMask, activeEncoding, activeBufBytes)
            track = built
            prevUnderruns = 0
            return built
        }

        fun writeFloatsLoop(data: FloatArray, count: Int) {
            if (count <= 0) return
            var offset = 0
            var retries = 0
            while (offset < count && running.get()) {
                val cur = ensureTrack() ?: return
                val w = cur.write(data, offset, count - offset, AudioTrack.WRITE_BLOCKING)
                if (w < 0) {
                    logSink("[GGPS4-AUDIO] #$cid Float write err=$w, rebuilding AudioTrack")
                    try { cur.stop(); cur.release() } catch (_: Exception) {}
                    track = null
                    retries++
                    if (retries > 1) return
                } else if (w == 0) {
                    return
                } else {
                    offset += w
                    checkUnderrunAndGrow(cur)
                }
            }
        }

        fun writeBytesLoop(data: ByteArray, len: Int) {
            if (len <= 0) return
            var offset = 0
            var retries = 0
            while (offset < len && running.get()) {
                val cur = ensureTrack() ?: return
                val w = cur.write(data, offset, len - offset)
                if (w < 0) {
                    logSink("[GGPS4-AUDIO] #$cid PCM write err=$w, rebuilding AudioTrack")
                    try { cur.stop(); cur.release() } catch (_: Exception) {}
                    track = null
                    retries++
                    if (retries > 1) return
                } else if (w == 0) {
                    return
                } else {
                    offset += w
                    checkUnderrunAndGrow(cur)
                }
            }
        }

        fun scanPcm16Peak(buf: ByteArray, len: Int): Int {
            var peak = 0
            var i = 0
            while (i + 1 < len) {
                val lo = buf[i].toInt() and 0xFF
                val hi = buf[i + 1].toInt()
                val sample = (hi shl 8) or lo
                val a = abs(sample)
                if (a > peak) peak = a
                i += 2
            }
            return peak
        }

        try {
            val input = DataInputStream(client.inputStream)
            while (running.get()) {
                input.readFully(hdrBytes)
                val hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN)
                val code = hdr.get().toInt() and 0xFF
                val size = hdr.int
                if (size < 0 || size > 4 * 1024 * 1024) break
                if (size > 0) {
                    if (size > payloadBuf.size) {
                        payloadBuf = ByteArray(size)
                    }
                    input.readFully(payloadBuf, 0, size)
                }

                when (code) {
                    0 -> { // CLOSE: release track cleanly, keep socket open for port reuse
                        val cur = track
                        if (cur != null) {
                            try { cur.pause(); cur.flush(); cur.release() } catch (_: Exception) {}
                            track = null
                        }
                        writtenFrames = 0
                        prevUnderruns = 0
                        loggedFirstWrite = false
                        loggedNonZero = false
                        logSink("[GGPS4-AUDIO] #$cid CLOSE (track released, socket kept open)")
                    }
                    1 -> { // START
                        val cur = ensureTrack()
                        if (cur != null && cur.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            try { cur.play() } catch (_: Exception) {}
                        }
                    }
                    2 -> { // STOP
                        val cur = track
                        if (cur != null) {
                            try { cur.stop(); cur.flush() } catch (_: Exception) {}
                        }
                        writtenFrames = 0
                    }
                    3 -> { // PAUSE
                        val cur = track
                        if (cur != null) {
                            try { cur.pause() } catch (_: Exception) {}
                        }
                    }
                    4 -> { // PREPARE (channels:u8, sampleType:u8, sampleRate:u32 LE, bufferFrames:u32 LE)
                        val prepSrc = if (size >= 10) {
                            payloadBuf
                        } else {
                            input.readFully(prepFallback, 0, 10)
                            prepFallback
                        }
                        val payload = ByteBuffer.wrap(prepSrc, 0, 10).order(ByteOrder.LITTLE_ENDIAN)
                        val rawCh = (payload.get().toInt() and 0xFF).coerceIn(1, 8)
                        val sampleType = payload.get().toInt() and 0xFF
                        val sampleRate = payload.int.coerceIn(8000, 192000)
                        val reqFrames = payload.int.coerceAtLeast(256)

                        val outChCount = if (rawCh == 1) 1 else 2
                        val outChMask = if (rawCh == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                        val encoding = when (sampleType) {
                            0 -> AudioFormat.ENCODING_PCM_8BIT
                            1, 2 -> AudioFormat.ENCODING_PCM_16BIT
                            3, 4 -> AudioFormat.ENCODING_PCM_FLOAT
                            else -> AudioFormat.ENCODING_PCM_16BIT
                        }
                        val bytesPerSample = when (sampleType) {
                            0 -> 1
                            1, 2 -> 2
                            3, 4 -> 4
                            else -> 2
                        }
                        val inFrameBytes = (rawCh * bytesPerSample).coerceAtLeast(1)
                        val outFrameBytes = outChCount * bytesPerSample
                        val minBuf = AudioTrack.getMinBufferSize(sampleRate, outChMask, encoding)
                            .coerceAtLeast(outFrameBytes * 512)
                        // Balanced ~45-85ms buffer: avoids 360ms lag while preventing Bluetooth/load underruns
                        val rawBuf = maxOf(minBuf * 2, reqFrames * outFrameBytes * 2, outFrameBytes * 1536)
                        val bufBytes = ((rawBuf + outFrameBytes - 1) / outFrameBytes) * outFrameBytes

                        val cur = track
                        val canReuse = cur != null &&
                            cur.state == AudioTrack.STATE_INITIALIZED &&
                            activeSampleRate == sampleRate &&
                            activeOutChMask == outChMask &&
                            activeEncoding == encoding &&
                            activeBufBytes == bufBytes

                        activeInChannels = rawCh
                        activeInFrameBytes = inFrameBytes
                        activeSampleType = sampleType
                        activeSampleRate = sampleRate
                        activeOutChMask = outChMask
                        activeEncoding = encoding
                        activeBufBytes = bufBytes
                        writtenFrames = 0
                        prevUnderruns = 0
                        loggedFirstWrite = false
                        loggedNonZero = false

                        if (canReuse && cur != null) {
                            try {
                                cur.flush()
                                if (cur.playState != AudioTrack.PLAYSTATE_PLAYING) cur.play()
                            } catch (_: Exception) {}
                            logSink("[GGPS4-AUDIO] #$cid Reused track rate=$sampleRate inCh=$rawCh->outCh=$outChCount type=$sampleType buf=$bufBytes")
                        } else {
                            if (cur != null) {
                                try { cur.stop(); cur.release() } catch (_: Exception) {}
                            }
                            track = buildAudioTrack(sampleRate, outChMask, encoding, bufBytes)
                            logSink("[GGPS4-AUDIO] #$cid Prepared rate=$sampleRate inCh=$rawCh->outCh=$outChCount type=$sampleType buf=$bufBytes")
                        }
                    }
                    5 -> { // WRITE PCM
                        if (size > 0) {
                            when (activeSampleType) {
                                3, 4 -> { // FLOATLE (3) / FLOATBE (4)
                                    val count = size / 4
                                    if (count > 0) {
                                        if (floatInBuf.size < count) floatInBuf = FloatArray(count)
                                        val order = if (activeSampleType == 4) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
                                        ByteBuffer.wrap(payloadBuf, 0, count * 4).order(order).asFloatBuffer()
                                            .get(floatInBuf, 0, count)
                                        if (activeInChannels > 2) {
                                            val needed = (count / activeInChannels) * 2
                                            if (floatOutBuf.size < needed) floatOutBuf = FloatArray(needed)
                                            val outCount = downmixFloatToStereo(floatInBuf, count, activeInChannels, floatOutBuf)
                                            writeFloatsLoop(floatOutBuf, outCount)
                                        } else {
                                            writeFloatsLoop(floatInBuf, count)
                                        }
                                        if (!loggedFirstWrite) {
                                            loggedFirstWrite = true
                                            logSink("[GGPS4-AUDIO] #$cid First Float PCM (${size}B, inCh=$activeInChannels)")
                                        }
                                    }
                                }
                                2 -> { // S16BE
                                    if (activeInChannels > 2) {
                                        val needed = (size / (activeInChannels * 2)) * 4
                                        if (downmixBytes.size < needed) downmixBytes = ByteArray(needed)
                                        val outLen = downmixPcm16ToStereo(payloadBuf, size, activeInChannels, true, downmixBytes)
                                        writeBytesLoop(downmixBytes, outLen)
                                    } else {
                                        var i = 0
                                        while (i + 1 < size) {
                                            val tmp = payloadBuf[i]
                                            payloadBuf[i] = payloadBuf[i + 1]
                                            payloadBuf[i + 1] = tmp
                                            i += 2
                                        }
                                        writeBytesLoop(payloadBuf, size)
                                    }
                                    if (!loggedFirstWrite) {
                                        loggedFirstWrite = true
                                        logSink("[GGPS4-AUDIO] #$cid First S16BE PCM (${size}B, inCh=$activeInChannels)")
                                    }
                                }
                                1 -> { // S16LE (99% fast path — zero copy, zero allocation)
                                    if (activeInChannels > 2) {
                                        val needed = (size / (activeInChannels * 2)) * 4
                                        if (downmixBytes.size < needed) downmixBytes = ByteArray(needed)
                                        val outLen = downmixPcm16ToStereo(payloadBuf, size, activeInChannels, false, downmixBytes)
                                        if (!loggedFirstWrite || !loggedNonZero) {
                                            val peak = scanPcm16Peak(downmixBytes, outLen)
                                            if (!loggedFirstWrite) {
                                                loggedFirstWrite = true
                                                logSink("[GGPS4-AUDIO] #$cid First S16LE PCM (${size}B, inCh=$activeInChannels, peak=$peak)")
                                            }
                                            if (!loggedNonZero && peak > 0) {
                                                loggedNonZero = true
                                                logSink("[GGPS4-AUDIO] #$cid Audible signal active (peak=$peak)")
                                            }
                                        }
                                        writeBytesLoop(downmixBytes, outLen)
                                    } else {
                                        if (!loggedFirstWrite || !loggedNonZero) {
                                            val peak = scanPcm16Peak(payloadBuf, size)
                                            if (!loggedFirstWrite) {
                                                loggedFirstWrite = true
                                                logSink("[GGPS4-AUDIO] #$cid First S16LE PCM (${size}B, inCh=$activeInChannels, peak=$peak)")
                                            }
                                            if (!loggedNonZero && peak > 0) {
                                                loggedNonZero = true
                                                logSink("[GGPS4-AUDIO] #$cid Audible signal active (peak=$peak)")
                                            }
                                        }
                                        writeBytesLoop(payloadBuf, size)
                                    }
                                }
                                else -> { // U8 (0)
                                    writeBytesLoop(payloadBuf, size)
                                    if (!loggedFirstWrite) {
                                        loggedFirstWrite = true
                                        logSink("[GGPS4-AUDIO] #$cid First U8 PCM (${size}B, inCh=$activeInChannels)")
                                    }
                                }
                            }
                            writtenFrames += size / activeInFrameBytes
                        }
                    }
                    6 -> { // DRAIN
                        val cur = track
                        if (cur != null) {
                            try { cur.flush() } catch (_: Exception) {}
                        }
                    }
                    7 -> { // POINTER -> 4-byte LE frames
                        sendIntReply(writtenFrames)
                    }
                    8 -> { // MIN_BUFFER_SIZE -> 4-byte LE bytes
                        val minSrc = if (size >= 6) {
                            payloadBuf
                        } else {
                            input.readFully(minBufFallback, 0, 6)
                            minBufFallback
                        }
                        val p = ByteBuffer.wrap(minSrc, 0, 6).order(ByteOrder.LITTLE_ENDIAN)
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
            // Normal socket close
        } catch (e: Exception) {
            if (running.get()) {
                logSink("[GGPS4-AUDIO] #$cid Client ended: ${e.message}")
            }
        } finally {
            val cur = track
            if (cur != null) {
                try { cur.stop(); cur.release() } catch (_: Exception) {}
            }
            try { client.close() } catch (_: Exception) {}
            clients.remove(client)
        }
    }

    fun stop() {
        running.set(false)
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
