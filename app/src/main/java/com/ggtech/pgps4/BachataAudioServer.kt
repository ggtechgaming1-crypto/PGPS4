package com.ggtech.pgps4

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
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

    fun start(onLog: (String) -> Unit = {}) {
        stop()
        try {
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
                        Thread({ handleClient(client) }, "GGPS4-AudioClient").start()
                    } catch (_: Exception) {
                        break
                    }
                }
            }, "GGPS4-AudioServer").start()
            onLog("[GGPS4-AUDIO] Listening on ${socketFile.absolutePath}")
        } catch (e: Exception) {
            onLog("[GGPS4-AUDIO] Failed to start: ${e.message}")
        }
    }

    private fun handleClient(client: LocalSocket) {
        var track: AudioTrack? = null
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
                    4 -> { // Prepare
                        if (payloadBytes != null && payloadBytes.size >= 10) {
                            val payload = ByteBuffer.wrap(payloadBytes).order(ByteOrder.LITTLE_ENDIAN)
                            val channels = payload.get().toInt() and 0xFF
                            payload.get() // sample type (S16 stereo)
                            val sampleRate = payload.int.coerceIn(8000, 192000)
                            val reqBuf = payload.int
                            val chMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                            val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
                            val bufBytes = maxOf(minBuf, reqBuf * 4, 4096)
                            try { track?.stop(); track?.release() } catch (_: Exception) {}
                            track = AudioTrack.Builder()
                                .setAudioAttributes(
                                    AudioAttributes.Builder()
                                        .setUsage(AudioAttributes.USAGE_GAME)
                                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                        .build()
                                )
                                .setAudioFormat(
                                    AudioFormat.Builder()
                                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                        .setSampleRate(sampleRate)
                                        .setChannelMask(chMask)
                                        .build()
                                )
                                .setBufferSizeInBytes(bufBytes)
                                .setTransferMode(AudioTrack.MODE_STREAM)
                                .build()
                            track.play()
                        }
                    }
                    5 -> { // Write PCM
                        if (payloadBytes != null && track != null) {
                            track.write(payloadBytes, 0, payloadBytes.size)
                        }
                    }
                    0 -> break // Close
                }
            }
        } catch (_: Exception) {
        } finally {
            try { track?.stop(); track?.release() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
            clients.remove(client)
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        try { bindSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        bindSocket = null
        clients.forEach { try { it.close() } catch (_: Exception) {} }
        clients.clear()
        try { if (socketFile.exists()) socketFile.delete() } catch (_: Exception) {}
    }
}
