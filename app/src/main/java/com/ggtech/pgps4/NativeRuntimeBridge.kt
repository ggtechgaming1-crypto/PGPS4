package com.ggtech.pgps4

import android.view.Surface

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

    fun testGuestAddressSpace(): String {
        if (!loaded) return "GuestVA:NativeNotLoaded"
        return try {
            nativeTestGuestAddressSpace()
        } catch (t: Throwable) {
            "GuestVA:Err(${t.javaClass.simpleName})"
        }
    }

    fun testFastmemTrap(): String {
        if (!loaded) return "FastmemTrap:NativeNotLoaded"
        return try {
            nativeTestFastmemTrap()
        } catch (t: Throwable) {
            "FastmemTrap:Err(${t.javaClass.simpleName})"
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

    fun runVulkanComputeTest(): String {
        if (!loaded) return "SPIRV-Compute:NativeNotLoaded"
        return try {
            nativeRunVulkanComputeTest()
        } catch (t: Throwable) {
            "SPIRV-Compute:Err(${t.javaClass.simpleName})"
        }
    }

    fun runVulkanMemoryBench(): String {
        if (!loaded) return "VRAMBench:NativeNotLoaded"
        return try {
            nativeRunVulkanMemoryBench()
        } catch (t: Throwable) {
            "VRAMBench:Err(${t.javaClass.simpleName})"
        }
    }

    fun mapGuestElfDryRun(path: String): String {
        if (!loaded) return "GuestLoader:NativeNotLoaded"
        return try {
            nativeMapGuestElfDryRun(path)
        } catch (t: Throwable) {
            "GuestLoader:Err(${t.javaClass.simpleName})"
        }
    }

    fun updatePadState(buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int, l2: Int, r2: Int) {
        if (!loaded) return
        try {
            nativeUpdatePadState(buttons, lx, ly, rx, ry, l2, r2)
        } catch (_: Throwable) {
        }
    }

    fun readPadState(): String {
        if (!loaded) return "NativePad:NotLoaded"
        return try {
            nativeReadPadState()
        } catch (t: Throwable) {
            "NativePad:Err(${t.javaClass.simpleName})"
        }
    }

    fun startVulkanLoop(surface: Surface): String {
        if (!loaded) return "Loop:NativeNotLoaded"
        return try {
            nativeStartVulkanLoop(surface)
        } catch (t: Throwable) {
            "Loop:Err(${t.javaClass.simpleName})"
        }
    }

    fun stopVulkanLoop(): String {
        if (!loaded) return "Loop:NativeNotLoaded"
        return try {
            nativeStopVulkanLoop()
        } catch (t: Throwable) {
            "Loop:Err(${t.javaClass.simpleName})"
        }
    }

    fun getVulkanLoopStats(): String {
        if (!loaded) return "Loop:NativeNotLoaded"
        return try {
            nativeGetVulkanLoopStats()
        } catch (t: Throwable) {
            "Loop:Err(${t.javaClass.simpleName})"
        }
    }

    fun testAudioOut(playTone: Boolean): String {
        if (!loaded) return "AAudio:NativeNotLoaded"
        return try {
            nativeTestAudioOut(playTone)
        } catch (t: Throwable) {
            "AAudio:Err(${t.javaClass.simpleName})"
        }
    }

    private external fun nativeInspectSystem(): String
    private external fun nativeInspectJitAndCpu(): String
    private external fun nativeTestGuestAddressSpace(): String
    private external fun nativeTestFastmemTrap(): String
    private external fun nativeCheckExecutable(path: String): String
    private external fun nativeCheckMountNoExec(path: String): String
    private external fun nativeInspectVulkan(): String
    private external fun nativeInspectVulkanPs4Compat(): String
    private external fun nativeRunVulkanComputeTest(): String
    private external fun nativeRunVulkanMemoryBench(): String
    private external fun nativeMapGuestElfDryRun(path: String): String
    private external fun nativeUpdatePadState(buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int, l2: Int, r2: Int)
    private external fun nativeReadPadState(): String
    private external fun nativeStartVulkanLoop(surface: Surface): String
    private external fun nativeStopVulkanLoop(): String
    private external fun nativeGetVulkanLoopStats(): String
    private external fun nativeTestAudioOut(playTone: Boolean): String
}
