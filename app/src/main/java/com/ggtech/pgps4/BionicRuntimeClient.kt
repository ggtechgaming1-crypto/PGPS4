package com.ggtech.pgps4

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.view.Surface
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader

object BionicRuntimeClient {
    @Volatile private var serviceMessenger: Messenger? = null
    @Volatile private var activeConn: ServiceConnection? = null
    @Volatile private var logWritePfd: ParcelFileDescriptor? = null
    @Volatile private var logReadPfd: ParcelFileDescriptor? = null

    fun isAvailable(context: Context): Boolean {
        val libDir = File(context.applicationInfo.nativeLibraryDir)
        return File(libDir, "libbachata_native_runtime.so").exists()
    }

    fun start(
        context: Context,
        surface: Surface,
        argv: Array<String>,
        envp: Array<String>,
        workDir: String,
        initialFpsLimit: Int = 0,
        onLog: (String) -> Unit,
        onExit: (Int) -> Unit
    ) {
        stop(context)
        val appCtx = context.applicationContext
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        logReadPfd = readEnd
        logWritePfd = writeEnd

        Thread({
            try {
                BufferedReader(InputStreamReader(FileInputStream(readEnd.fileDescriptor))).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        if (logReadPfd !== readEnd) break
                        onLog(line!!)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try { readEnd.close() } catch (_: Throwable) {}
            }
        }, "PGPS4-BionicLogReader").start()

        val ended = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var conn: ServiceConnection
        fun finish(code: Int) {
            if (activeConn !== conn || !ended.compareAndSet(false, true)) return
            try { writeEnd.close() } catch (_: Throwable) {}
            // Keep the normal exit bound until stop() retires the native process.
            if (serviceMessenger == null) {
                activeConn = null
                serviceMessenger = null
                try { appCtx.unbindService(conn) } catch (_: Throwable) {}
            }
            onExit(code)
        }
        val clientMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                if (msg.what == BionicRuntimeService.MSG_EXIT) {
                    val code = msg.data.getInt(BionicRuntimeService.KEY_EXIT_CODE, -1)
                    finish(code)
                }
            }
        })

        conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (activeConn !== this || ended.get()) {
                    try { writeEnd.close() } catch (_: Throwable) {}
                    return
                }
                val remote = Messenger(binder)
                serviceMessenger = remote
                try {
                    val m = Message.obtain(null, BionicRuntimeService.MSG_START)
                    m.replyTo = clientMessenger
                    m.data = Bundle().apply {
                        putParcelable(BionicRuntimeService.KEY_SURFACE, surface)
                        putParcelable(BionicRuntimeService.KEY_LOG_FD, writeEnd)
                        putStringArray(BionicRuntimeService.KEY_ARGV, argv)
                        putStringArray(BionicRuntimeService.KEY_ENVP, envp)
                        putString(BionicRuntimeService.KEY_WORKDIR, workDir)
                        putInt(BionicRuntimeService.KEY_FPS_LIMIT, initialFpsLimit)
                    }
                    remote.send(m)
                } catch (t: Throwable) {
                    onLog("[PGPS4-BIONIC] IPC send failed: ${t.message}")
                    finish(-1)
                } finally {
                    try { writeEnd.close() } catch (_: Throwable) {}
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (activeConn !== this) return
                serviceMessenger = null
                onLog("[PGPS4-BIONIC] :native_runtime process disconnected")
                finish(-2)
            }
            override fun onBindingDied(name: ComponentName) {
                finish(-2)
            }
            override fun onNullBinding(name: ComponentName) {
                finish(-2)
            }
        }

        activeConn = conn
        val intent = Intent(appCtx, BionicRuntimeService::class.java)
        val bound = appCtx.bindService(intent, conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        if (!bound) {
            try { writeEnd.close() } catch (_: Throwable) {}
            onLog("[PGPS4-BIONIC] ERROR: Could not bind BionicRuntimeService")
            finish(-1)
        }
    }

    fun setFpsLimit(fps: Int) {
        try {
            serviceMessenger?.send(Message.obtain(null, BionicRuntimeService.MSG_SET_FPS_LIMIT, fps, 0))
        } catch (_: Throwable) {}
    }

    fun stop(context: Context?) {
        try {
            serviceMessenger?.send(Message.obtain(null, BionicRuntimeService.MSG_STOP))
        } catch (_: Throwable) {}
        serviceMessenger = null
        val conn = activeConn
        activeConn = null
        if (conn != null && context != null) {
            try { context.applicationContext.unbindService(conn) } catch (_: Throwable) {}
        }
        try { logWritePfd?.close() } catch (_: Throwable) {}
        logWritePfd = null
        try { logReadPfd?.close() } catch (_: Throwable) {}
        logReadPfd = null
    }
}
