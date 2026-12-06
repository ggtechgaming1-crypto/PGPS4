package com.ggtech.pgps4

object NativeRuntimeBridge {
    private var loaded = false

    init {
        loaded = try {
            System.loadLibrary("pgps4_native")
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun inspectSystem(): String {
        if (!loaded) {
            return "Native:NotLoaded"
        }
        return try {
            nativeInspectSystem()
        } catch (t: Throwable) {
            "Native:Err(${t.javaClass.simpleName})"
        }
    }

    private external fun nativeInspectSystem(): String
}
