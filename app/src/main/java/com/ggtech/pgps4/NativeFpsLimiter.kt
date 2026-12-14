package com.ggtech.pgps4

object NativeFpsLimiter {
    @Volatile
    private var loaded: Boolean = false

    init {
        try {
            System.loadLibrary("pgps4_native")
            loaded = true
        } catch (_: Throwable) {
            loaded = false
        }
    }

    fun installAndSet(initialFps: Int): String {
        if (!loaded) return "FPS-Pacer:pgps4_native-not-loaded"
        return try {
            nativeInstallFpsPacer(initialFps)
        } catch (t: Throwable) {
            "FPS-Pacer:JNI-err(${t.message})"
        }
    }

    fun setLimit(fps: Int) {
        if (!loaded) return
        try {
            nativeSetFpsLimit(fps)
        } catch (_: Throwable) {}
    }

    fun getSwapchainStats(): String {
        if (!loaded) return ""
        return try {
            nativeGetSwapchainStats()
        } catch (_: Throwable) {
            ""
        }
    }

    private external fun nativeInstallFpsPacer(initialFps: Int): String
    private external fun nativeSetFpsLimit(fps: Int)
    private external fun nativeGetSwapchainStats(): String
}
