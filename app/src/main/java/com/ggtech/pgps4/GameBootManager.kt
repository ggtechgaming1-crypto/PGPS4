package com.ggtech.pgps4

import android.view.Surface
import java.io.File

data class ActiveGameSessionInfo(
    val title: String,
    val titleId: String,
    val ebootPath: String,
    val sessionDir: String,
    val bootSummary: String,
    val fexBridgeNote: String
)

object GameBootManager {

    @Volatile
    private var fexProcess: Process? = null

    @Volatile
    private var fexOutputNote: String = "FEX CPU Bridge: Idle"

    fun startSession(
        bin: Ps4BinaryInfo,
        pgps4Root: File,
        appFilesDir: File,
        surface: Surface
    ): Result<ActiveGameSessionInfo> {
        val ebootPath = bin.filePath
            ?: return Result.failure(IllegalStateException("Selected game has no local file path"))

        val title = bin.sfoTitle ?: bin.sfoTitleId ?: bin.name
        val safeId = (bin.sfoTitleId ?: bin.name.substringBefore('/'))
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "GAME_SESSION" }

        // Prepare session & VFS directories
        val sessionDir = File(pgps4Root, "sessions/$safeId").apply { if (!exists()) mkdirs() }
        val saveDir = File(pgps4Root, "vfs/user/home/10000000/savedata/$safeId").apply { if (!exists()) mkdirs() }
        val gameDir = File(ebootPath).parentFile?.absolutePath ?: ""

        // Write VFS mount map file for session diagnostics & FEX bridge
        try {
            File(sessionDir, "vfs_mounts.txt").writeText(
                buildString {
                    appendLine("TITLE=$title")
                    appendLine("TITLE_ID=$safeId")
                    appendLine("/app0=$gameDir")
                    appendLine("/savedata0=${saveDir.absolutePath}")
                    appendLine("/system/common/lib=${File(pgps4Root, "vfs/system/common/lib").absolutePath}")
                    appendLine("/system/priv/lib=${File(pgps4Root, "vfs/system/priv/lib").absolutePath}")
                }
            )
        } catch (_: Exception) {
        }

        stopFexGuestProcess()
        val nativeRes = NativeRuntimeBridge.startGameSession(ebootPath, sessionDir.absolutePath, surface)
        if (!nativeRes.startsWith("Session:LIVE")) {
            return Result.failure(IllegalStateException(nativeRes))
        }

        // Launch FEX x86_64 guest bridge if staged internal FEXLoader + RootFS exist
        val fexNote = tryStartFexBridge(pgps4Root, appFilesDir, sessionDir)
        fexOutputNote = fexNote

        return Result.success(
            ActiveGameSessionInfo(
                title = title,
                titleId = safeId,
                ebootPath = ebootPath,
                sessionDir = sessionDir.absolutePath,
                bootSummary = nativeRes,
                fexBridgeNote = fexNote
            )
        )
    }

    fun stopSession(): String {
        stopFexGuestProcess()
        fexOutputNote = "FEX CPU Bridge: Stopped"
        return NativeRuntimeBridge.stopGameSession()
    }

    fun getFexBridgeNote(): String {
        val embedded = NativeRuntimeBridge.getFexBridgeStatus()
        return if (embedded.contains("Embedded Active") || embedded.contains("FEXCore ARM64 JIT:")) embedded else fexOutputNote
    }

    fun pushPad(state: DualShockState) {
        val mask = state.pressedButtons.fold(0) { acc, b ->
            acc or DualShockInputMapper.orbisMaskForButton(b)
        }
        val lxB = ((state.lx * 127f) + 128f).toInt().coerceIn(0, 255)
        val lyB = ((state.ly * 127f) + 128f).toInt().coerceIn(0, 255)
        val rxB = ((state.rx * 127f) + 128f).toInt().coerceIn(0, 255)
        val ryB = ((state.ry * 127f) + 128f).toInt().coerceIn(0, 255)
        val l2B = (state.l2 * 255f).toInt().coerceIn(0, 255)
        val r2B = (state.r2 * 255f).toInt().coerceIn(0, 255)
        NativeRuntimeBridge.updatePadState(mask, lxB, lyB, rxB, ryB, l2B, r2B)
        NativeRuntimeBridge.pushSessionPad(mask, lxB, lyB, rxB, ryB, l2B, r2B)
    }

    private fun tryStartFexBridge(pgps4Root: File, appFilesDir: File, sessionDir: File): String {
        val stagedFex = File(appFilesDir, "fex_bin/FEXLoader")
        val rootfsDir = File(pgps4Root, "runtime/fex/rootfs")
        val unpackedElf = File(sessionDir, "eboot_unpacked.elf")
        val hasRootfs = rootfsDir.exists() && (rootfsDir.listFiles()?.isNotEmpty() == true)

        val embeddedFex = NativeRuntimeBridge.getFexBridgeStatus()
        if (embeddedFex.contains("Embedded Active")) {
            return embeddedFex
        }
        if (!stagedFex.exists() || !stagedFex.canExecute()) {
            return "FEX CPU: Not staged (HLE + Vulkan VideoOut LIVE; FEX/VFS tab se FEXLoader load+stage karo)"
        }
        if (!hasRootfs) {
            return "FEX CPU: RootFS missing (HLE + Vulkan VideoOut LIVE; FEX/VFS tab se RootFS load karo)"
        }
        if (!unpackedElf.exists()) {
            return "FEX CPU: Unpacked ELF missing (HLE + Vulkan VideoOut LIVE)"
        }

        return try {
            val pb = ProcessBuilder(
                stagedFex.absolutePath,
                "--rootfs", rootfsDir.absolutePath,
                unpackedElf.absolutePath
            )
            val env = pb.environment()
            env["FEX_ROOTFS"] = rootfsDir.absolutePath
            env["FEX_APP_CONFIG_LOCATION"] = File(pgps4Root, "runtime/fex/config").absolutePath
            env["PGPS4_SESSION_DIR"] = sessionDir.absolutePath
            pb.redirectErrorStream(true)
            val logFile = File(sessionDir, "fex_guest.log")
            pb.redirectOutput(logFile)
            fexProcess = pb.start()
            "FEX CPU: Spawned -> ${unpackedElf.name} (log: fex_guest.log)"
        } catch (e: Exception) {
            "FEX CPU: Launch err (${e.message}) — HLE + Vulkan LIVE"
        }
    }

    private fun stopFexGuestProcess() {
        try {
            fexProcess?.destroy()
        } catch (_: Exception) {
        }
        fexProcess = null
    }
}
