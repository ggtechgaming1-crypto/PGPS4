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

    private fun handleClient(client: LocalSocket) {
        var track: AudioTrack? = null
        var activeSampleType = 1
        var loggedFirstWrite = false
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
                            val rawCh = payload.get().toInt() and 0xFF
                            val sampleType = payload.get().toInt() and 0xFF
                            val sampleRate = payload.int.coerceIn(8000, 192000)
                            val reqFrames = payload.int.coerceAtLeast(256)

                            val chMask = when (rawCh) {
                                1 -> AudioFormat.CHANNEL_OUT_MONO
                                2 -> AudioFormat.CHANNEL_OUT_STEREO
                                6 -> AudioFormat.CHANNEL_OUT_5POINT1
                                8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
                                else -> AudioFormat.CHANNEL_OUT_STEREO
                            }
                            val chCount = when (rawCh) {
                                1, 2, 6, 8 -> rawCh
                                else -> 2
                            }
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
                            val frameBytes = chCount * bytesPerSample
                            val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, encoding)
                                .coerceAtLeast(frameBytes * 256)
                            val rawBuf = maxOf(minBuf, reqFrames * frameBytes, 4096)
                            val bufBytes = ((rawBuf + frameBytes - 1) / frameBytes) * frameBytes

                            try { track?.stop(); track?.release() } catch (_: Exception) {}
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
                                        .setChannelMask(chMask)
                                        .build()
                                )
                                .setBufferSizeInBytes(bufBytes)
                                .setTransferMode(AudioTrack.MODE_STREAM)
                            if (Build.VERSION.SDK_INT >= 26) {
                                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                            }
                            track = builder.build()
                            activeSampleType = sampleType
                            loggedFirstWrite = false
                            track.play()
                            logSink("[GGPS4-AUDIO] Prepared rate=$sampleRate ch=$chCount type=$sampleType frames=$reqFrames buf=$bufBytes")
                        }
                    }
                    5 -> { // Write PCM
                        if (payloadBytes != null && payloadBytes.isNotEmpty() && track != null) {
                            when (activeSampleType) {
                                3, 4 -> { // FLOATLE (3) / FLOATBE (4)
                                    val count = payloadBytes.size / 4
                                    if (count > 0) {
                                        val order = if (activeSampleType == 4) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
                                        val fb = ByteBuffer.wrap(payloadBytes, 0, count * 4).order(order).asFloatBuffer()
                                        val floats = FloatArray(count)
                                        fb.get(floats)
                                        track.write(floats, 0, floats.size, AudioTrack.WRITE_BLOCKING)
                                    }
                                }
                                2 -> { // S16BE -> swap to LE
                                    var i = 0
                                    while (i + 1 < payloadBytes.size) {
                                        val tmp = payloadBytes[i]
                                        payloadBytes[i] = payloadBytes[i + 1]
                                        payloadBytes[i + 1] = tmp
                                        i += 2
                                    }
                                    track.write(payloadBytes, 0, payloadBytes.size)
                                }
                                else -> { // U8 (0) or S16LE (1)
                                    track.write(payloadBytes, 0, payloadBytes.size)
                                }
                            }
                            if (!loggedFirstWrite) {
                                loggedFirstWrite = true
                                logSink("[GGPS4-AUDIO] Streaming live PCM (${payloadBytes.size} bytes, type=$activeSampleType)")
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
