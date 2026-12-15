package com.ggtech.pgps4

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class BachataAudioServer(private val socketFile: File) {
    private val running = AtomicBoolean(false)
    private var bindSocket: LocalSocket? = null
    private var serverSocket: LocalServerSocket? = null
    private val clients = CopyOnWriteArrayList<LocalSocket>()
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
                        logSink("[GGPS4-AUDIO] Client connected to ${socketFile.name}")
                        Thread({ handleClient(client) }, "GGPS4-AudioClient").start()
                    } catch (_: Exception) {
                        break
                    }
                }
            }, "GGPS4-AudioServer").start()
            logSink("[GGPS4-AUDIO] Listening on ${socketFile.absolutePath}")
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

    private fun downmixFloatToStereo(src: FloatArray, inCh: Int): FloatArray {
        val frames = src.size / inCh
        if (frames <= 0) return FloatArray(0)
        val out = FloatArray(frames * 2)
        var s = 0
        var d = 0
        when (inCh) {
            8 -> {
                for (f in 0 until frames) {
                    val fl = src[s]; val fr = src[s + 1]; val fc = src[s + 2]; val lfe = src[s + 3]
                    val bl = src[s + 4]; val br = src[s + 5]; val sl = src[s + 6]; val sr = src[s + 7]
                    out[d] = (fl + 0.707f * fc + 0.5f * lfe + 0.6f * bl + 0.6f * sl).coerceIn(-1f, 1f)
                    out[d + 1] = (fr + 0.707f * fc + 0.5f * lfe + 0.6f * br + 0.6f * sr).coerceIn(-1f, 1f)
                    s += 8; d += 2
                }
            }
            6 -> {
                for (f in 0 until frames) {
                    val fl = src[s]; val fr = src[s + 1]; val fc = src[s + 2]; val lfe = src[s + 3]
                    val bl = src[s + 4]; val br = src[s + 5]
                    out[d] = (fl + 0.707f * fc + 0.5f * lfe + 0.707f * bl).coerceIn(-1f, 1f)
                    out[d + 1] = (fr + 0.707f * fc + 0.5f * lfe + 0.707f * br).coerceIn(-1f, 1f)
                    s += 6; d += 2
                }
            }
            4 -> {
                for (f in 0 until frames) {
                    val fl = src[s]; val fr = src[s + 1]; val bl = src[s + 2]; val br = src[s + 3]
                    out[d] = (fl + 0.707f * bl).coerceIn(-1f, 1f)
                    out[d + 1] = (fr + 0.707f * br).coerceIn(-1f, 1f)
                    s += 4; d += 2
                }
            }
            else -> {
                for (f in 0 until frames) {
                    out[d] = src[s].coerceIn(-1f, 1f)
                    out[d + 1] = src[s + 1].coerceIn(-1f, 1f)
                    s += inCh; d += 2
                }
            }
        }
        return out
    }

    private fun downmixPcm16ToStereo(src: ByteArray, inCh: Int, bigEndian: Boolean): ByteArray {
        val frameBytes = inCh * 2
        val frames = src.size / frameBytes
        if (frames <= 0) return ByteArray(0)
        val out = ByteArray(frames * 4)
        val inBuf = ByteBuffer.wrap(src, 0, frames * frameBytes)
            .order(if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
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
        return out
    }

    private fun handleClient(client: LocalSocket) {
        var track: AudioTrack? = null
        var activeSampleType = 1
        var activeInChannels = 2
        var activeSampleRate = 48000
        var activeOutChMask = AudioFormat.CHANNEL_OUT_STEREO
        var activeEncoding = AudioFormat.ENCODING_PCM_16BIT
        var activeBufBytes = 0
        var loggedFirstWrite = false

        fun ensureTrackAndWriteFloats(data: FloatArray) {
            if (data.isEmpty() || activeBufBytes <= 0) return
            var t = track ?: buildAudioTrack(activeSampleRate, activeOutChMask, activeEncoding, activeBufBytes).also { track = it }
            if (t == null) return
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                try { t.play() } catch (_: Exception) {}
            }
            val written = t.write(data, 0, data.size, AudioTrack.WRITE_BLOCKING)
            if (written < 0) {
                logSink("[GGPS4-AUDIO] Float write err=$written, rebuilding AudioTrack")
                try { t.stop(); t.release() } catch (_: Exception) {}
                track = buildAudioTrack(activeSampleRate, activeOutChMask, activeEncoding, activeBufBytes)
                track?.write(data, 0, data.size, AudioTrack.WRITE_BLOCKING)
            }
        }

        fun ensureTrackAndWriteBytes(data: ByteArray) {
            if (data.isEmpty() || activeBufBytes <= 0) return
            var t = track ?: buildAudioTrack(activeSampleRate, activeOutChMask, activeEncoding, activeBufBytes).also { track = it }
            if (t == null) return
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                try { t.play() } catch (_: Exception) {}
            }
            val written = t.write(data, 0, data.size)
            if (written < 0) {
                logSink("[GGPS4-AUDIO] PCM write err=$written, rebuilding AudioTrack")
                try { t.stop(); t.release() } catch (_: Exception) {}
                track = buildAudioTrack(activeSampleRate, activeOutChMask, activeEncoding, activeBufBytes)
                track?.write(data, 0, data.size)
            }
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
                    4 -> { // Prepare (channels:u8, sampleType:u8, sampleRate:u32 LE, bufferFrames:u32 LE)
                        if (payloadBytes != null && payloadBytes.size >= 10) {
                            val payload = ByteBuffer.wrap(payloadBytes).order(ByteOrder.LITTLE_ENDIAN)
                            val rawCh = (payload.get().toInt() and 0xFF).coerceIn(1, 8)
                            val sampleType = payload.get().toInt() and 0xFF
                            val sampleRate = payload.int.coerceIn(8000, 192000)
                            val reqFrames = payload.int.coerceAtLeast(256)

                            // Always output Mono (1ch) or Stereo (2ch) to Android AudioTrack;
                            // downmix 4/6/8-ch PS4 surround streams cleanly so gameplay SFX never mute.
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
                            val outFrameBytes = outChCount * bytesPerSample
                            val minBuf = AudioTrack.getMinBufferSize(sampleRate, outChMask, encoding)
                                .coerceAtLeast(outFrameBytes * 512)
                            val rawBuf = maxOf(minBuf * 3, reqFrames * outFrameBytes * 2, outFrameBytes * 2048)
                            val bufBytes = ((rawBuf + outFrameBytes - 1) / outFrameBytes) * outFrameBytes

                            try { track?.stop(); track?.release() } catch (_: Exception) {}
                            activeInChannels = rawCh
                            activeSampleType = sampleType
                            activeSampleRate = sampleRate
                            activeOutChMask = outChMask
                            activeEncoding = encoding
                            activeBufBytes = bufBytes
                            loggedFirstWrite = false
                            track = buildAudioTrack(sampleRate, outChMask, encoding, bufBytes)
                            logSink("[GGPS4-AUDIO] Prepared rate=$sampleRate inCh=$rawCh->outCh=$outChCount type=$sampleType buf=$bufBytes")
                        }
                    }
                    5 -> { // Write PCM
                        if (payloadBytes != null && payloadBytes.isNotEmpty()) {
                            when (activeSampleType) {
                                3, 4 -> { // FLOATLE (3) / FLOATBE (4)
                                    val count = payloadBytes.size / 4
                                    if (count > 0) {
                                        val order = if (activeSampleType == 4) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
                                        val fb = ByteBuffer.wrap(payloadBytes, 0, count * 4).order(order).asFloatBuffer()
                                        val floats = FloatArray(count)
                                        fb.get(floats)
                                        val outFloats = if (activeInChannels > 2) downmixFloatToStereo(floats, activeInChannels) else floats
                                        ensureTrackAndWriteFloats(outFloats)
                                    }
                                }
                                2 -> { // S16BE
                                    if (activeInChannels > 2) {
                                        ensureTrackAndWriteBytes(downmixPcm16ToStereo(payloadBytes, activeInChannels, true))
                                    } else {
                                        var i = 0
                                        while (i + 1 < payloadBytes.size) {
                                            val tmp = payloadBytes[i]
                                            payloadBytes[i] = payloadBytes[i + 1]
                                            payloadBytes[i + 1] = tmp
                                            i += 2
                                        }
                                        ensureTrackAndWriteBytes(payloadBytes)
                                    }
                                }
                                1 -> { // S16LE
                                    if (activeInChannels > 2) {
                                        ensureTrackAndWriteBytes(downmixPcm16ToStereo(payloadBytes, activeInChannels, false))
                                    } else {
                                        ensureTrackAndWriteBytes(payloadBytes)
                                    }
                                }
                                else -> { // U8 (0)
                                    ensureTrackAndWriteBytes(payloadBytes)
                                }
                            }
                            if (!loggedFirstWrite) {
                                loggedFirstWrite = true
                                logSink("[GGPS4-AUDIO] Streaming live PCM (${payloadBytes.size}B, inCh=$activeInChannels, type=$activeSampleType)")
                            }
                        }
                    }
                    0 -> break // Close
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                logSink("[GGPS4-AUDIO] Client ended: ${e.message}")
            }
        } finally {
            try { track?.stop(); track?.release() } catch (_: Exception) {}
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
