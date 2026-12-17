package com.ggtech.pgps4

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object BachataControlServer {
    private val running = AtomicBoolean(false)
    private var boundSocket: LocalSocket? = null
    @Volatile private var serverSocket: LocalServerSocket? = null
    private var clientSocket: LocalSocket? = null
    @Volatile private var writer: BufferedWriter? = null
    private var acceptThread: Thread? = null
    private var logCb: ((String) -> Unit)? = null
    private val writeExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PGPS4-CtrlTx").apply { isDaemon = true }
    }

    @Volatile var socketPath: String = ""
        private set
    @Volatile var contractToken: String = ""
        private set

    private val activeKeys = mutableSetOf<XKeycode>()
    private val inputSeq = AtomicLong(0L)
    private val frameEventCount = AtomicLong(0L)
    @Volatile private var extraMask: Int = 0
    @Volatile private var targetRefreshMilliHz: Int = 60000

    // PS4 OrbisPad button bitmasks
    private const val BTN_L3       = 0x00000002
    private const val BTN_R3       = 0x00000004
    private const val BTN_OPTIONS  = 0x00000008
    private const val BTN_UP       = 0x00000010
    private const val BTN_RIGHT    = 0x00000020
    private const val BTN_DOWN     = 0x00000040
    private const val BTN_LEFT     = 0x00000080
    private const val BTN_L2       = 0x00000100
    private const val BTN_R2       = 0x00000200
    private const val BTN_L1       = 0x00000400
    private const val BTN_R1       = 0x00000800
    private const val BTN_TRIANGLE = 0x00001000
    private const val BTN_CIRCLE   = 0x00002000
    private const val BTN_CROSS    = 0x00004000
    private const val BTN_SQUARE   = 0x00008000
    private const val BTN_TOUCHPAD = 0x00100000

    fun start(baseDir: File, onLog: (String) -> Unit): Pair<String, String> {
        stop()
        logCb = onLog
        baseDir.mkdirs()
        val token = UUID.randomUUID().toString().replace("-", "").lowercase()
        val sockFile = File(baseDir, "ctrl.sock")
        if (sockFile.exists()) sockFile.delete()
        socketPath = sockFile.absolutePath
        contractToken = token
        frameEventCount.set(0L)
        running.set(true)

        try {
            val bindSock = LocalSocket(LocalSocket.SOCKET_STREAM)
            bindSock.bind(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            try { android.system.Os.chmod(socketPath, 438) } catch (_: Throwable) {}
            android.system.Os.listen(bindSock.fileDescriptor, 8)
            boundSocket = bindSock
            val srv = LocalServerSocket(bindSock.fileDescriptor)
            serverSocket = srv
            onLog("[PGPS4-CTRL] Listening on $socketPath (exists=${sockFile.exists()})")
            acceptThread = Thread(acceptLoop@ {
                while (running.get() && serverSocket === srv) {
                    try {
                        val client = srv.accept() ?: break
                        synchronized(this) {
                            if (!running.get() || serverSocket !== srv) {
                                client.close()
                                return@acceptLoop
                            }
                            try { clientSocket?.close() } catch (_: Throwable) {}
                            clientSocket = client
                            writer = BufferedWriter(OutputStreamWriter(client.outputStream))
                        }
                        onLog("[PGPS4-CTRL] Controller transport attached ($socketPath)")
                        sendRaw("BACHATA/1 HELLO version=2 contract=$contractToken\n")
                        pushSnapshot()
                        val reader = BufferedReader(InputStreamReader(client.inputStream))
                        while (running.get() && serverSocket === srv) {
                            val line = reader.readLine() ?: break
                            if (serverSocket !== srv) break
                            if (line.startsWith("BACHATA/1 EVENT Frame") && !line.startsWith("BACHATA/1 EVENT FrameGen")) {
                                val seen = frameEventCount.incrementAndGet()
                                if (seen <= 3L) {
                                    onLog("[PGPS4-CTRL] RX: $line")
                                }
                                GameBootManager.onControlFrameEvent(line)
                                continue
                            }
                            if (line.startsWith("BACHATA/1 EVENT FrameGen")) {
                                GameBootManager.onControlFrameGenEvent(line)
                                continue
                            }
                            if (line.startsWith("BACHATA/1 ERROR") || line.startsWith("BACHATA/1 HELLO") || line.startsWith("BACHATA/1 EVENT ")) {
                                onLog("[PGPS4-CTRL] RX: $line")
                            }
                            if (line.startsWith("BACHATA/1 HELLO")) {
                                pushSnapshot()
                                pushDisplayRefresh()
                            }
                        }
                    } catch (t: Throwable) {
                        if (running.get() && serverSocket === srv) {
                            onLog("[PGPS4-CTRL] Accept loop note: ${t.message}")
                            Thread.sleep(100)
                        }
                    }
                }
            }, "PGPS4-CtrlSrv").apply { isDaemon = true; start() }
        } catch (t: Throwable) {
            onLog("[PGPS4-CTRL] Socket start warning: ${t.message}")
        }
        return socketPath to contractToken
    }

    private fun sendRaw(line: String) {
        // Never hold the lifecycle lock during blocking socket I/O.
        val target = writer ?: return
        writeExec.execute {
            if (!running.get() || writer !== target) return@execute
            try {
                target.write(line)
                target.flush()
            } catch (t: Exception) {
                if (writer === target) logCb?.invoke("[PGPS4-CTRL] TX error: ${t.message}")
            }
        }
    }

    fun onKeyChange(key: XKeycode, pressed: Boolean) {
        synchronized(activeKeys) {
            val changed = if (pressed) activeKeys.add(key) else activeKeys.remove(key)
            if (!changed) return
        }
        pushSnapshot()
    }

    fun onMaskChange(mask: Int, pressed: Boolean) {
        extraMask = if (pressed) (extraMask or mask) else (extraMask and mask.inv())
        pushSnapshot()
    }

    private fun pushSnapshot() {
        var buttons = extraMask
        var lx = 128
        var ly = 128
        var rx = 128
        var ry = 128
        var l2 = 0
        var r2 = 0

        synchronized(activeKeys) {
            if (XKeycode.KEY_UP in activeKeys) buttons = buttons or BTN_UP
            if (XKeycode.KEY_DOWN in activeKeys) buttons = buttons or BTN_DOWN
            if (XKeycode.KEY_LEFT in activeKeys) buttons = buttons or BTN_LEFT
            if (XKeycode.KEY_RIGHT in activeKeys) buttons = buttons or BTN_RIGHT

            if (XKeycode.KEY_A in activeKeys) lx = 0
            if (XKeycode.KEY_D in activeKeys) lx = 255
            if (XKeycode.KEY_W in activeKeys) ly = 0
            if (XKeycode.KEY_S in activeKeys) ly = 255

            if (XKeycode.KEY_J in activeKeys) rx = 0
            if (XKeycode.KEY_L in activeKeys) rx = 255
            if (XKeycode.KEY_I in activeKeys) ry = 0
            if (XKeycode.KEY_K in activeKeys) ry = 255

            if (XKeycode.KEY_N in activeKeys) buttons = buttons or BTN_CROSS
            if (XKeycode.KEY_B in activeKeys) buttons = buttons or BTN_CIRCLE
            if (XKeycode.KEY_V in activeKeys) buttons = buttons or BTN_SQUARE
            if (XKeycode.KEY_C in activeKeys) buttons = buttons or BTN_TRIANGLE

            if (XKeycode.KEY_Q in activeKeys) buttons = buttons or BTN_L1
            if (XKeycode.KEY_U in activeKeys) buttons = buttons or BTN_R1
            if (XKeycode.KEY_E in activeKeys) { buttons = buttons or BTN_L2; l2 = 255 }
            if (XKeycode.KEY_O in activeKeys) { buttons = buttons or BTN_R2; r2 = 255 }

            if (XKeycode.KEY_X in activeKeys) buttons = buttons or BTN_L3
            if (XKeycode.KEY_M in activeKeys) buttons = buttons or BTN_R3

            if (XKeycode.KEY_ENTER in activeKeys) buttons = buttons or BTN_OPTIONS
            if (XKeycode.KEY_SPACE in activeKeys) buttons = buttons or BTN_TOUCHPAD
        }

        if ((buttons and BTN_L2) != 0) l2 = 255
        if ((buttons and BTN_R2) != 0) r2 = 255

        val seq = inputSeq.incrementAndGet()
        val unsignedButtons = buttons.toLong() and 0xFFFFFFFFL
        val line = "BACHATA/1 INPUT slot=0 seq=$seq buttons=$unsignedButtons lx=$lx ly=$ly rx=$rx ry=$ry l2=$l2 r2=$r2 touch=0 tx=0 ty=0\n"
        sendRaw(line)
    }

    fun setTargetRefreshHz(hz: Int) {
        val cleanHz = hz.coerceIn(24, 240)
        targetRefreshMilliHz = cleanHz * 1000
        if (running.get()) {
            pushDisplayRefresh()
        }
    }

    private fun pushDisplayRefresh() {
        val mhz = targetRefreshMilliHz
        if (mhz <= 0) return
        val periodNs = (1_000_000_000_000L / mhz.toLong()).coerceAtLeast(1_000_000L)
        sendRaw("BACHATA/1 CONTROL DisplayRefresh millihz=$mhz\n")
        sendRaw("BACHATA/1 CONTROL DisplayVsync period_ns=$periodNs\n")
    }

    fun stop() {
        running.set(false)
        frameEventCount.set(0L)
        synchronized(activeKeys) { activeKeys.clear() }
        extraMask = 0
        synchronized(this) {
            // The socket owns the stream. Closing a buffered writer can block flushing stale input.
            writer = null
            try { clientSocket?.shutdownOutput() } catch (_: Throwable) {}
            try { clientSocket?.shutdownInput() } catch (_: Throwable) {}
            try { clientSocket?.close() } catch (_: Throwable) {}
            try { serverSocket?.close() } catch (_: Throwable) {}
            try { boundSocket?.close() } catch (_: Throwable) {}
            clientSocket = null
            serverSocket = null
            boundSocket = null
        }
    }
}
