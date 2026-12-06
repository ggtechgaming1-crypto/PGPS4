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
        if (!loaded) return "Native:NotLoaded"
        return try {
            nativeInspectSystem()
        } catch (t: Throwable) {
            "Native:Err(${t.javaClass.simpleName})"
        }
    }

    fun checkExecutable(path: String): String {
        if (!loaded) return "Native:NotLoaded"
        return try {
            nativeCheckExecutable(path)
        } catch (t: Throwable) {
            "Native:Err(${t.javaClass.simpleName})"
        }
    }

    fun checkMountNoExec(path: String): String {
        if (!loaded) return "Native:NotLoaded"
        return try {
            nativeCheckMountNoExec(path)
        } catch (t: Throwable) {
            "Native:Err(${t.javaClass.simpleName})"
        }
    }

    fun inspectVulkan(): String {
        if (!loaded) return "Vulkan:NativeNotLoaded"
        return try {
            nativeInspectVulkan()
        } catch (t: Throwable) {
            "Vulkan:Err(${t.javaClass.simpleName})"
        }
    }

    private external fun nativeInspectSystem(): String
    private external fun nativeCheckExecutable(path: String): String
    private external fun nativeCheckMountNoExec(path: String): String
    private external fun nativeInspectVulkan(): String
}
