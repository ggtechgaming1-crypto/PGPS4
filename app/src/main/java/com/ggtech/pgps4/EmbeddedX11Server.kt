package com.ggtech.pgps4

import android.net.LocalSocket
import android.net.LocalSocketAddress
import org.bachatas4.xserver.xconnector.UnixSocketConfig
import org.bachatas4.xserver.xconnector.XConnectorEpoll
import org.bachatas4.xserver.xserver.ScreenInfo
import org.bachatas4.xserver.xserver.XClientConnectionHandler
import org.bachatas4.xserver.xserver.XClientRequestHandler
import java.net.DatagramPacket
import java.net.DatagramSocket
import org.bachatas4.xserver.xserver.XKeycode
import org.bachatas4.xserver.xserver.Window
import org.bachatas4.xserver.xserver.WindowManager
import org.bachatas4.xserver.xserver.XServer
import org.bachatas4.xserver.xserver.events.Event
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class EmbeddedX11Server(
    private val width: Int,
    private val height: Int,
    private val onLog: (String) -> Unit
) {
    @Volatile
    private var connector: XConnectorEpoll? = null

    @Volatile
    private var xServer: XServer? = null

    @Volatile
    private var tcpServer: ServerSocket? = null

    @Volatile
    private var running = false

    private val activeClosables = CopyOnWriteArrayList<Closeable>()
    private val inputExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "GGPS4-X11-Input").apply { isDaemon = true } }

    fun start(): String {
        stop()
        val displayCandidates = listOf(7, 8, 9, 10, 11)
        var lastError: Throwable? = null

        for (displayNum in displayCandidates) {
            var conn: XConnectorEpoll? = null
            var srvSock: ServerSocket? = null
            try {
                val abstractPath = "/tmp/.X11-unix/X$displayNum"
                val server = XServer(ScreenInfo(width, height))
                val socketConfig = UnixSocketConfig.createAbstract(abstractPath)
                conn = XConnectorEpoll(
                    socketConfig,
                    XClientConnectionHandler(server),
                    XClientRequestHandler()
                )
                conn.setCanReceiveAncillaryMessages(true)
                conn.setInitialInputBufferCapacity(262144)
                conn.setInitialOutputBufferCapacity(262144)
                conn.setMultithreadedClients(false)
                XConnectorEpoll.debugLogger = XConnectorEpoll.DebugLogger { onLog(it) }
                conn.start()

                val tcpPort = 6000 + displayNum
                srvSock = ServerSocket(tcpPort, 16, InetAddress.getByName("127.0.0.1"))

                xServer = server
                connector = conn
                tcpServer = srvSock
                running = true

                startTcpBridgeLoop(srvSock, abstractPath, tcpPort)

                val displayStr = "127.0.0.1:$displayNum"
                onLog("[GGPS4] Inbuilt X11 Server ready on DISPLAY=$displayStr (TCP $tcpPort -> $abstractPath, ${width}x${height})")
                return displayStr
            } catch (t: Throwable) {
                lastError = t
                try { srvSock?.close() } catch (_: Throwable) {}
                try { conn?.destroy() } catch (_: Throwable) {}
            }
        }

        onLog("[WARN] Inbuilt X11 start failed (${lastError?.message}), falling back to 127.0.0.1:0")
        return "127.0.0.1:0"
    }

    private fun startTcpBridgeLoop(srvSock: ServerSocket, abstractPath: String, tcpPort: Int) {
        Thread({
            while (running && !srvSock.isClosed) {
                val tcpClient: Socket = try {
                    srvSock.accept()
                } catch (_: Throwable) {
                    break
                }
                Thread({
                    bridgeClient(tcpClient, abstractPath, tcpPort)
                }, "GGPS4-X11-Bridge").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "GGPS4-X11-Accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun bridgeClient(tcpClient: Socket, abstractPath: String, tcpPort: Int) {
        val localClient = LocalSocket()
        activeClosables.add(tcpClient)
        activeClosables.add(localClient)
        try {
            tcpClient.tcpNoDelay = true
            tcpClient.keepAlive = true
            try { tcpClient.receiveBufferSize = 262144; tcpClient.sendBufferSize = 262144 } catch (_: Throwable) {}
            localClient.connect(LocalSocketAddress(abstractPath, LocalSocketAddress.Namespace.ABSTRACT))
            try { localClient.receiveBufferSize = 262144; localClient.sendBufferSize = 262144 } catch (_: Throwable) {}
            onLog("[GGPS4-X11] Client connected via inbuilt TCP 127.0.0.1:$tcpPort")

            val t1 = Thread({
                val r1 = pipeStream(tcpClient.getInputStream(), localClient.outputStream)
                if (running) onLog("[GGPS4-X11] T2U closed while running: $r1")
                try { localClient.shutdownOutput() } catch (_: Throwable) {}
            }, "GGPS4-X11-T2U").apply {
                isDaemon = true
                start()
            }

            val r2 = pipeStream(localClient.inputStream, tcpClient.getOutputStream())
            if (running) onLog("[GGPS4-X11] Local->TCP closed while running: $r2")
            try { tcpClient.shutdownOutput() } catch (_: Throwable) {}
            try { t1.join(500) } catch (_: Throwable) {}
        } catch (t: Throwable) {
            if (running) {
                onLog("[GGPS4-X11] Bridge error: ${t.message}")
            }
        } finally {
            activeClosables.remove(tcpClient)
            activeClosables.remove(localClient)
            try { tcpClient.close() } catch (_: Throwable) {}
            try { localClient.close() } catch (_: Throwable) {}
        }
    }

    private fun pipeStream(input: InputStream, output: OutputStream): String {
        val buf = ByteArray(65536)
        return try {
            while (running) {
                val n = input.read(buf)
                if (n <= 0) return "EOF(n=$n)"
                output.write(buf, 0, n)
                output.flush()
            }
            "stopped"
        } catch (t: Throwable) {
            "${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun findKeyWindow(win: Window?, root: Window): Window? {
        if (win == null) return null
        val children = win.children
        if (children != null) {
            for (i in children.size - 1 downTo 0) {
                val found = findKeyWindow(children[i], root)
                if (found != null) return found
            }
        }
        if (win != root && win.attributes.isEnabled && win.hasEventListenerFor(Event.KEY_PRESS)) {
            return win
        }
        return null
    }

    private fun ensureGameWindowFocusedLocked(server: XServer) {
        val wm = server.windowManager ?: return
        val focused = wm.focusedWindow
        if (focused != null && focused != wm.rootWindow && focused.hasEventListenerFor(Event.KEY_PRESS)) {
            return
        }
        val candidate = findKeyWindow(wm.rootWindow, wm.rootWindow)
        if (candidate != null) {
            wm.setFocus(candidate, WindowManager.FocusRevertTo.POINTER_ROOT)
        }
    }

    private val udpSocket: DatagramSocket by lazy { DatagramSocket() }
    private val loopbackAddr: java.net.InetAddress by lazy { java.net.InetAddress.getByName("127.0.0.1") }

    private fun mapKeycodeToOrbisMask(keycode: XKeycode): Int = when (keycode) {
        XKeycode.KEY_X -> 0x2        // L3
        XKeycode.KEY_M -> 0x4        // R3
        XKeycode.KEY_ENTER -> 0x8    // Options
        XKeycode.KEY_UP, XKeycode.KEY_W -> 0x10      // Up
        XKeycode.KEY_RIGHT, XKeycode.KEY_D -> 0x20   // Right
        XKeycode.KEY_DOWN, XKeycode.KEY_S -> 0x40    // Down
        XKeycode.KEY_LEFT, XKeycode.KEY_A -> 0x80    // Left
        XKeycode.KEY_E -> 0x100      // L2
        XKeycode.KEY_O -> 0x200      // R2
        XKeycode.KEY_Q -> 0x400      // L1
        XKeycode.KEY_U -> 0x800      // R1
        XKeycode.KEY_C -> 0x1000     // Triangle
        XKeycode.KEY_B -> 0x2000     // Circle
        XKeycode.KEY_N -> 0x4000     // Cross
        XKeycode.KEY_V -> 0x8000     // Square
        XKeycode.KEY_SPACE -> 0x100000 // TouchPad
        else -> 0
    }

    private fun sendUdpPadEvent(keycode: XKeycode, pressed: Boolean) {
        val mask = mapKeycodeToOrbisMask(keycode)
        if (mask == 0) return
        inputExecutor.execute {
            try {
                val buf = byteArrayOf(
                    (mask and 0xFF).toByte(),
                    ((mask ushr 8) and 0xFF).toByte(),
                    ((mask ushr 16) and 0xFF).toByte(),
                    ((mask ushr 24) and 0xFF).toByte(),
                    if (pressed) 1.toByte() else 0.toByte()
                )
                udpSocket.send(DatagramPacket(buf, buf.size, loopbackAddr, 41964))
            } catch (_: Throwable) {
            }
        }
    }

    fun injectKeyPress(keycode: XKeycode) {
        sendUdpPadEvent(keycode, true)
    }

    fun injectKeyRelease(keycode: XKeycode) {
        sendUdpPadEvent(keycode, false)
    }

    fun stop() {
        running = false
        try { tcpServer?.close() } catch (_: Throwable) {}
        tcpServer = null
        for (c in activeClosables) {
            try { c.close() } catch (_: Throwable) {}
        }
        activeClosables.clear()
        try { connector?.destroy() } catch (_: Throwable) {}
        connector = null
        xServer = null
    }
}
