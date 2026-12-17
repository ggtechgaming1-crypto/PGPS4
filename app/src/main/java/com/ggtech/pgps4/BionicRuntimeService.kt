package com.ggtech.pgps4

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.view.Surface
import com.bachatas4.android.runtime.device.AdrenoPerformanceBridge
import com.bachatas4.android.runtime.process.NativeRuntimeBridge
import org.libsdl.app.SDLActivity
import org.libsdl.app.SDLAudioManager
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class BionicRuntimeService : Service() {

    companion object {
        const val MSG_START = 1
        const val MSG_STOP = 2
        const val MSG_EXIT = 3
        const val MSG_SET_FPS_LIMIT = 4
        const val KEY_SURFACE = "surface"
        const val KEY_LOG_FD = "log_fd"
        const val KEY_ARGV = "argv"
        const val KEY_ENVP = "envp"
        const val KEY_WORKDIR = "work_dir"
        const val KEY_EXIT_CODE = "exit_code"
        const val KEY_FPS_LIMIT = "fps_limit"
    }

    private val running = AtomicBoolean(false)
    @Volatile private var replyClient: Messenger? = null

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_START -> {
                    replyClient = msg.replyTo
                    val data = msg.data
                    data.classLoader = Surface::class.java.classLoader
                    @Suppress("DEPRECATION")
                    val surface = data.getParcelable<Surface>(KEY_SURFACE)
                    @Suppress("DEPRECATION")
                    val logPfd = data.getParcelable<ParcelFileDescriptor>(KEY_LOG_FD)
                    val argv = data.getStringArray(KEY_ARGV) ?: emptyArray()
                    val envp = data.getStringArray(KEY_ENVP) ?: emptyArray()
                    val workDir = data.getString(KEY_WORKDIR) ?: filesDir.absolutePath
                    val fpsLimit = data.getInt(KEY_FPS_LIMIT, 0)
                    startNative(surface, logPfd, argv, envp, workDir, fpsLimit)
                }
                MSG_STOP -> {
                    stopNativeAndExit()
                }
                MSG_SET_FPS_LIMIT -> {
                    NativeFpsLimiter.setLimit(msg.arg1)
                }
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private val logWriteLock = Any()
    private var cachedLogPfd: ParcelFileDescriptor? = null
    private var cachedLogOut: FileOutputStream? = null

    private fun writeLine(pfd: ParcelFileDescriptor?, text: String) {
        if (pfd == null) return
        synchronized(logWriteLock) {
            try {
                if (cachedLogPfd !== pfd) {
                    cachedLogPfd = pfd
                    cachedLogOut = FileOutputStream(pfd.fileDescriptor)
                }
                cachedLogOut?.write((text + "\n").toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) {}
        }
    }

    private fun startNative(
        surface: Surface?,
        logPfd: ParcelFileDescriptor?,
        argv: Array<String>,
        envp: Array<String>,
        workDir: String,
        initialFpsLimit: Int
    ) {
        if (!running.compareAndSet(false, true)) {
            writeLine(logPfd, "[PGPS4-BIONIC] Already running in :native_runtime")
            return
        }
        Thread({
            var code = -1
            var activeAudioServer: BachataAudioServer? = null
            try {
                if (surface == null || !surface.isValid) {
                    writeLine(logPfd, "[PGPS4-BIONIC] ERROR: Invalid Surface passed to :native_runtime")
                    return@Thread
                }
                if (!NativeRuntimeBridge.isLoaded()) {
                    writeLine(logPfd, "[PGPS4-BIONIC] ERROR: libbachata_native_runtime.so load failed: ${NativeRuntimeBridge.getLoadError()}")
                    return@Thread
                }
                val skipPacer = envp.contains("PGPS4_SKIP_PACER=1")
                val pacerStatus = if (skipPacer) "Compatibility (hook skipped)"
                    else NativeFpsLimiter.installAndSet(initialFpsLimit)
                writeLine(logPfd, "[PGPS4-FPS] $pacerStatus | requested=${if (initialFpsLimit > 0) "${initialFpsLimit}fps" else "Auto"}")
                                try {
                    SDLActivity.setContext(applicationContext)
                    SDLAudioManager.setContext(applicationContext)
                    SDLAudioManager.initialize()
                    SDLAudioManager.nativeSetupJNI()
                    writeLine(logPfd, "[PGPS4-AUDIO] SDLAudioManager JNI ready (AAudio/OpenSLES)")
                } catch (t: Throwable) {
                    writeLine(logPfd, "[PGPS4-AUDIO] SDLAudioManager init note: ${t.javaClass.simpleName}: ${t.message}")
                }
                try {
                    val alsaEnv = envp.firstOrNull { it.startsWith("BACHATA_ALSA_SOCKET=") }
                        ?.substringAfter("BACHATA_ALSA_SOCKET=")
                        ?.trim()
                        .orEmpty()
                    val sockFile = if (alsaEnv.isNotEmpty()) File(alsaEnv) else File(File(filesDir, "runtime"), "audio.sock")
                    sockFile.parentFile?.mkdirs()
                    activeAudioServer = BachataAudioServer(sockFile)
                    activeAudioServer?.start { msg -> writeLine(logPfd, msg) }
                } catch (t: Throwable) {
                    writeLine(logPfd, "[PGPS4-AUDIO] ALSA bridge note: ${t.message}")
                }
                val thermalProfile = envp.firstOrNull { it.startsWith("PGPS4_THERMAL_PROFILE=") }
                    ?.substringAfter("PGPS4_THERMAL_PROFILE=")
                    ?.trim()
                    .orEmpty()
                    .ifEmpty { "balanced" }
                val turboMsg = if (thermalProfile == "turbo") {
                    AdrenoPerformanceBridge.enableTurboSafe()
                } else {
                    "Thermal=$thermalProfile (Adreno Turbo OFF - anti-throttle)"
                }
                writeLine(logPfd, "[PGPS4-BIONIC] :native_runtime PID=${Process.myPid()} | $turboMsg")
                writeLine(logPfd, "[PGPS4-BIONIC] Launching Direct Android Bionic shadPS4 (Zero X11 / Zero Vortek)")
                NativeRuntimeBridge.setExitListener { exitCode ->
                    writeLine(logPfd, "[PGPS4-BIONIC] onNativeExit($exitCode)")
                }
                val fd = logPfd?.fd ?: -1
                val fpsReporter = if (skipPacer) null else Thread({
                    while (running.get()) {
                        try {
                            Thread.sleep(500L)
                            if (!running.get()) break
                            val stats = NativeFpsLimiter.getSwapchainStats()
                            if (stats.isNotEmpty() && !stats.startsWith("0.0|")) {
                                writeLine(logPfd, "PGPS4_SC_FPS=$stats")
                            }
                        } catch (_: Throwable) {
                            break
                        }
                    }
                }, "PGPS4-SwapchainFps").apply {
                    isDaemon = true
                    start()
                }
                try {
                    code = NativeRuntimeBridge.run(surface, false, argv, envp, workDir, fd)
                } finally {
                    running.set(false)
                    try { fpsReporter?.interrupt() } catch (_: Throwable) {}
                }
                writeLine(logPfd, "[PGPS4-BIONIC] NativeRuntimeBridge.run returned $code")
            } catch (t: Throwable) {
                android.util.Log.e("PGPS4-BIONIC", "Runtime failure", t)
                writeLine(logPfd, "[PGPS4-BIONIC] EXCEPTION: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                try { activeAudioServer?.stop() } catch (_: Throwable) {}
                try { SDLAudioManager.release(applicationContext) } catch (_: Throwable) {}
                running.set(false)
                try { logPfd?.close() } catch (_: Throwable) {}
                try { surface?.release() } catch (_: Throwable) {}
                notifyExit(code)
            }
        }, "PGPS4-BionicCore").start()
    }

    private fun notifyExit(code: Int) {
        try {
            val m = Message.obtain(null, MSG_EXIT)
            m.data = Bundle().apply { putInt(KEY_EXIT_CODE, code) }
            replyClient?.send(m)
        } catch (_: Throwable) {}
    }

    private fun stopNativeAndExit() {
        Thread({
            try {
                if (NativeRuntimeBridge.isLoaded()) {
                    NativeRuntimeBridge.stop()
                }
            } catch (_: Throwable) {}
            try { Thread.sleep(300L) } catch (_: Throwable) {}
            Process.killProcess(Process.myPid())
        }, "PGPS4-BionicStop").start()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (running.get()) {
            stopNativeAndExit()
        }
    }
}
