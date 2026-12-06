package com.ggtech.pgps4

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PreflightCheckItem(
    val label: String,
    val passed: Boolean,
    val detail: String
)

data class PreflightReport(
    val passedCount: Int,
    val totalCount: Int,
    val items: List<PreflightCheckItem>,
    val reportText: String
)

object Ps4LaunchPreflight {

    fun buildReport(
        runtimeState: FexRuntimeState?,
        vfsState: Ps4VfsState?,
        nativeInfo: String,
        jitCpuInfo: String,
        guestVaInfo: String,
        fastmemResult: String,
        vulkanInfo: String,
        vulkanPs4Compat: String,
        spirvComputeResult: String,
        vramBenchResult: String,
        audioInfo: String,
        gamepadCount: Int,
        selectedPkg: PkgInfo?,
        inspectedBin: Ps4BinaryInfo?
    ): PreflightReport {
        val checks = listOf(
            PreflightCheckItem(
                "ARM64 Device",
                runtimeState?.isArm64Device == true,
                runtimeState?.supportedAbis?.joinToString(",") ?: "unknown"
            ),
            PreflightCheckItem(
                "Vulkan 1.1+ GPU",
                vulkanInfo.startsWith("Vulkan:OK"),
                vulkanInfo.lineSequence().firstOrNull() ?: vulkanInfo
            ),
            PreflightCheckItem(
                "SPIR-V Compute",
                spirvComputeResult.startsWith("SPIRV-Compute:OK"),
                spirvComputeResult
            ),
            PreflightCheckItem(
                "JIT W^X / Fastmem",
                jitCpuInfo.contains("W^X(mprotect):OK") && fastmemResult.startsWith("FastmemTrap:OK"),
                "$fastmemResult"
            ),
            PreflightCheckItem(
                "Guest VA Reserve",
                guestVaInfo.contains("4G:1") || guestVaInfo.contains("2G:1"),
                guestVaInfo.replace("\n", " | ")
            ),
            PreflightCheckItem(
                "FEXLoader Binary",
                runtimeState?.fexBinaryPresent == true && runtimeState.fexElfArch == "AArch64",
                "${runtimeState?.fexElfArch ?: "None"}/${runtimeState?.fexElfClass ?: "-"} (staged:${runtimeState?.internalBinaryPresent == true})"
            ),
            PreflightCheckItem(
                "Linux RootFS",
                runtimeState?.rootfsPresent == true,
                "entries=${runtimeState?.rootfsEntryCount ?: 0}, size=${runtimeState?.formattedRootfsSize() ?: "0MB"}"
            ),
            PreflightCheckItem(
                "AAudio 48kHz",
                audioInfo.startsWith("AAudio:OK"),
                audioInfo
            ),
            PreflightCheckItem(
                "PS4 VFS / SPRX",
                vfsState != null,
                vfsState?.summaryLine() ?: "not ready"
            ),
            PreflightCheckItem(
                "Game Target",
                selectedPkg != null || inspectedBin != null,
                inspectedBin?.name ?: selectedPkg?.name ?: "No PKG or eboot.bin selected"
            )
        )

        val passed = checks.count { it.passed }
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val text = buildString {
            appendLine("=== PGPS4 ENGINE PREFLIGHT REPORT ($stamp) ===")
            appendLine("Score: $passed / ${checks.size} checks ready")
            appendLine()
            for (c in checks) {
                val tag = if (c.passed) "[OK]" else "[PENDING]"
                appendLine("$tag ${c.label}: ${c.detail}")
            }
            appendLine()
            appendLine("System: $nativeInfo")
            appendLine("JIT/ISA: ${jitCpuInfo.replace("\n", " | ")}")
            appendLine("PS4-VK: ${vulkanPs4Compat.replace("\n", " | ")}")
            appendLine("VRAMBench: $vramBenchResult")
            appendLine("Gamepads: $gamepadCount")
        }

        return PreflightReport(
            passedCount = passed,
            totalCount = checks.size,
            items = checks,
            reportText = text
        )
    }

    fun writeReportFile(pgps4Root: File, report: PreflightReport): File {
        val logsDir = File(pgps4Root, "runtime/fex/logs")
        if (!logsDir.exists()) logsDir.mkdirs()
        val outFile = File(logsDir, "pgps4_report.txt")
        outFile.writeText(report.reportText)
        return outFile
    }
}
