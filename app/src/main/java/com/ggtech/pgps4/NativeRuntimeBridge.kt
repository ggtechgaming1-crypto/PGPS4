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

    fun inspectJitAndCpu(): String {
        if (!loaded) return "JIT/CPU:NativeNotLoaded"
        return try {
            nativeInspectJitAndCpu()
        } catch (t: Throwable) {
            "JIT/CPU:Err(${t.javaClass.simpleName})"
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

    fun inspectVulkanPs4Compat(): String {
        if (!loaded) return "PS4-Vulkan:NativeNotLoaded"
        return try {
            nativeInspectVulkanPs4Compat()
        } catch (t: Throwable) {
            "PS4-Vulkan:Err(${t.javaClass.simpleName})"
        }
    }

    private external fun nativeInspectSystem(): String
    private external fun nativeInspectJitAndCpu(): String
    private external fun nativeCheckExecutable(path: String): String
    private external fun nativeCheckMountNoExec(path: String): String
    private external fun nativeInspectVulkan(): String
    private external fun nativeInspectVulkanPs4Compat(): String
}
