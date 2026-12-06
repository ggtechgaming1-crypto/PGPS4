package com.ggtech.pgps4

import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class FexRuntimeState(
    val supportedAbis: List<String>,
    val isArm64Device: Boolean,
    val pkgDirReady: Boolean,
    val fexConfigReady: Boolean,
    val fexConfigContent: String,
    val configuredThreads: Int,
    val tsoEnabled: Boolean,
    val multiblockEnabled: Boolean,
    val fexBinaryPresent: Boolean,
    val fexBinaryExecutable: Boolean,
    val fexElfArch: String,
    val fexElfClass: String,
    val fexInterpreterHint: String,
    val nativeExecCheck: String,
    val sdcardNoExecInfo: String,
    val internalBinaryPresent: Boolean,
    val internalExecCheck: String,
    val internalNoExecInfo: String,
    val rootfsPresent: Boolean,
    val rootfsEntryCount: Int,
    val rootfsSizeBytes: Long,
    val rootfsSubdirsPresent: List<String>,
    val rootfsKeyPathsPresent: List<String>,
    val lastProbeSummary: String,
    val fullProbeLog: String,
    val fexStderrLogText: String,
    val fexDirPath: String
) {
    fun formattedRootfsSize(): String {
        if (rootfsSizeBytes <= 0L) return "0.00 MB"
        val mb = rootfsSizeBytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%.2f MB", mb)
        }
    }

    fun statusLine(): String {
        val abi = if (isArm64Device) "ARM64:OK" else "ARM64:NO"
        val cfg = if (fexConfigReady) "Cfg:t$configuredThreads" else "Cfg:Missing"
        val bin = when {
            !fexBinaryPresent -> "FEX-Bin:Missing"
            !fexBinaryExecutable -> "FEX-Bin:NoExec($fexElfArch)"
            else -> "FEX-Bin:OK($fexElfArch/$fexElfClass)"
        }
        val rfs = if (rootfsPresent) "RootFS:OK($rootfsEntryCount)" else "RootFS:Missing"
        return "$abi | $cfg | $bin | $rfs"
    }

    fun readinessDetail(): String {
        if (!isArm64Device) return "Device is not arm64-v8a"
        if (!fexBinaryPresent) return "FEXLoader binary missing in runtime/fex/bin"
        if (fexElfArch != "AArch64" || fexElfClass != "ELF64") {
            return "FEXLoader arch mismatch ($fexElfArch/$fexElfClass); expected AArch64/ELF64"
        }
        if (!fexBinaryExecutable && !internalBinaryPresent) {
            return "FEXLoader not executable on /sdcard ($sdcardNoExecInfo); try Stage Internal"
        }
        if (!rootfsPresent) return "RootFS directory is empty"
        return "ARM64 + FEXLoader(AArch64/ELF64) + RootFS(${formattedRootfsSize()}) ready"
    }
}

object FexRuntimeManager {

    private val COMMON_ROOTFS_DIRS = listOf("usr", "lib", "lib64", "bin", "etc", "var", "tmp", "dev", "proc", "sys")
    private val KEY_ROOTFS_PATHS = listOf(
        "bin/sh",
        "usr/bin/env",
        "lib/ld-linux-aarch64.so.1",
        "lib64/ld-linux-x86-64.so.2",
        "etc/os-release"
    )
    private val INTERP_PATTERNS = listOf(
        "/lib/ld-linux-aarch64.so.1",
        "/lib64/ld-linux-aarch64.so.1",
        "/system/bin/linker64",
        "/lib64/ld-linux-x86-64.so.2"
    )

    private fun nowStamp(): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
    }

    private fun describeExitCode(code: Int): String {
        if (code == 0) return "OK(0)"
        if (code > 128) {
            val sig = code - 128
            val sigName = when (sig) {
                4 -> "SIGILL"
                6 -> "SIGABRT"
                7 -> "SIGBUS"
                8 -> "SIGFPE"
                9 -> "SIGKILL"
                11 -> "SIGSEGV"
                13 -> "SIGPIPE"
                15 -> "SIGTERM"
                else -> "SIG$sig"
            }
            return "Exit $code ($sigName)"
        }
        return "Exit $code"
    }

    private fun measureDirectoryBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        val entries = dir.listFiles() ?: return 0L
        for (entry in entries) {
            total += if (entry.isDirectory) {
                measureDirectoryBytes(entry)
            } else {
                entry.length().coerceAtLeast(0L)
            }
        }
        return total
    }

    private fun buildDefaultConfigJson(threads: Int, tsoEnabled: Boolean, multiblockEnabled: Boolean): String {
        val safeThreads = threads.coerceIn(1, 16)
        return """{
  "arch": "arm64",
  "backend": "fex",
  "threads": $safeThreads,
  "tso_enabled": $tsoEnabled,
  "multiblock": $multiblockEnabled,
  "pkg_dir": "/sdcard/PGPS4/pkg",
  "games_dir": "/sdcard/PGPS4/games",
  "extracted_dir": "/sdcard/PGPS4/extracted",
  "rootfs_dir": "/sdcard/PGPS4/runtime/fex/rootfs",
  "fex_binary": "/sdcard/PGPS4/runtime/fex/bin/FEXLoader",
  "log_dir": "/sdcard/PGPS4/runtime/fex/logs"
}
"""
    }

    private fun readConfiguredThreads(configFile: File, fallbackThreads: Int): Int {
        if (!configFile.exists() || !configFile.isFile) return fallbackThreads
        return try {
            val content = configFile.readText()
            val match = Regex("\"threads\"\\s*:\\s*(\\d+)").find(content)
            match?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 16) ?: fallbackThreads
        } catch (_: Exception) {
            fallbackThreads
        }
    }

    private fun readConfiguredBool(configFile: File, key: String, fallback: Boolean): Boolean {
        if (!configFile.exists() || !configFile.isFile) return fallback
        return try {
            val content = configFile.readText()
            val match = Regex("\"$key\"\\s*:\\s*(true|false)").find(content)
            when (match?.groupValues?.getOrNull(1)) {
                "true" -> true
                "false" -> false
                else -> fallback
            }
        } catch (_: Exception) {
            fallback
        }
    }

    private fun inspectElfDetails(file: File): Triple<String, String, String> {
        if (!file.exists() || !file.isFile || file.length() < 20L) return Triple("None", "-", "none")
        return try {
            val sample = ByteArray(8192)
            var read = 0
            file.inputStream().use { input ->
                read = input.read(sample).coerceAtLeast(0)
            }
            if (read < 20) return Triple("Short", "-", "none")
            val isElf = sample[0] == 0x7F.toByte() &&
                sample[1] == 'E'.code.toByte() &&
                sample[2] == 'L'.code.toByte() &&
                sample[3] == 'F'.code.toByte()
            if (!isElf) return Triple("NotELF", "-", "none")
            val elfClass = when (sample[4].toInt()) {
                1 -> "ELF32"
                2 -> "ELF64"
                else -> "CLS?"
            }
            val eMachine = ByteBuffer.wrap(sample, 18, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            val arch = when (eMachine) {
                0xB7 -> "AArch64"
                0x3E -> "x86_64"
                0x28 -> "ARM32"
                0x03 -> "x86"
                else -> String.format(Locale.US, "0x%02X", eMachine)
            }
            val blob = String(sample, 0, read, StandardCharsets.ISO_8859_1)
            val interp = INTERP_PATTERNS.firstOrNull { blob.contains(it) } ?: "static/unknown"
            Triple(arch, elfClass, interp)
        } catch (_: Exception) {
            Triple("ReadErr", "-", "none")
        }
    }

    fun writeSyncedConfig(pgps4Root: File): Int {
        val cpuThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 16)
        updateConfigOptions(pgps4Root, cpuThreads, tsoEnabled = true, multiblockEnabled = true)
        return cpuThreads
    }

    fun updateConfigOptions(
        pgps4Root: File,
        threads: Int,
        tsoEnabled: Boolean,
        multiblockEnabled: Boolean
    ) {
        val fexRoot = File(pgps4Root, "runtime/fex")
        val configDir = File(fexRoot, "config")
        if (!configDir.exists()) configDir.mkdirs()
        val configFile = File(configDir, "fex_default.json")
        configFile.writeText(buildDefaultConfigJson(threads, tsoEnabled, multiblockEnabled))
    }

    fun stageFexBinaryToInternal(pgps4Root: File, appFilesDir: File): Result<File> {
        return try {
            val src = File(pgps4Root, "runtime/fex/bin/FEXLoader")
            if (!src.exists() || !src.isFile || src.length() == 0L) {
                return Result.failure(IllegalStateException("FEXLoader missing in /sdcard/PGPS4/runtime/fex/bin"))
            }
            val internalBinDir = File(appFilesDir, "runtime/fex/bin")
            if (!internalBinDir.exists()) internalBinDir.mkdirs()
            val dst = File(internalBinDir, "FEXLoader")
            src.inputStream().use { input ->
                dst.outputStream().use { output -> input.copyTo(output) }
            }
            dst.setReadable(true, false)
            dst.setExecutable(true, false)
            Result.success(dst)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun clearProbeLog(pgps4Root: File) {
        val logsDir = File(pgps4Root, "runtime/fex/logs")
        if (!logsDir.exists()) logsDir.mkdirs()
        File(logsDir, "probe.log").writeText("")
        File(logsDir, "fex_stderr.log").writeText("")
    }

    fun clearRootfsContents(pgps4Root: File): Int {
        val rootfsDir = File(pgps4Root, "runtime/fex/rootfs")
        if (!rootfsDir.exists()) {
            rootfsDir.mkdirs()
            return 0
        }
        val children = rootfsDir.listFiles() ?: return 0
        var removed = 0
        for (child in children) {
            if (child.deleteRecursively()) {
                removed += 1
            }
        }
        return removed
    }

    fun deleteDefaultPkgFile(pgps4Root: File, fileName: String): Boolean {
        val cleanName = fileName.removePrefix("[Folder] ")
        val target = File(pgps4Root, "pkg/$cleanName")
        if (!target.exists() || !target.isFile) return false
        return target.delete()
    }

    fun appendDiagnosticSnapshot(
        pgps4Root: File,
        state: FexRuntimeState,
        nativeInfo: String,
        jitCpuInfo: String,
        guestVaInfo: String,
        vulkanInfo: String,
        vulkanPs4Compat: String,
        vulkanLoopStats: String,
        audioInfo: String,
        selectedPkg: PkgInfo?,
        inspectedBin: Ps4BinaryInfo?,
        gamepadCount: Int
    ): String {
        val logsDir = File(pgps4Root, "runtime/fex/logs")
        if (!logsDir.exists()) logsDir.mkdirs()
        val probeLog = File(logsDir, "probe.log")
        val stamp = nowStamp()
        val pkgSummary = if (selectedPkg != null) {
            "${selectedPkg.name} (${selectedPkg.formattedSize()}, ${selectedPkg.magicHex}, inBounds=${selectedPkg.tableOffsetInBounds}, entries=${selectedPkg.parsedEntries.size}, title=${selectedPkg.sfoTitle ?: selectedPkg.detectedTitleId ?: "none"})"
        } else {
            "none"
        }
        val binSummary = if (inspectedBin != null) {
            "${inspectedBin.name} (crc=${inspectedBin.headerCrc32Hex}, ${inspectedBin.format}, ${inspectedBin.elfMachine}/${inspectedBin.elfType}, entry=${inspectedBin.entryPointHex}, segs=${inspectedBin.segments.size}, dyn=${inspectedBin.dynamicTagsCount}, load=${inspectedBin.formattedLoadFootprint()}, mods=${inspectedBin.detectedModules.size})"
        } else {
            "none"
        }
        val block = buildString {
            appendLine("[$stamp] === PGPS4 DIAGNOSTIC SNAPSHOT ===")
            appendLine("Status: ${state.statusLine()} | TSO=${state.tsoEnabled} Multiblock=${state.multiblockEnabled}")
            appendLine("Readiness: ${state.readinessDetail()}")
            appendLine("ELF/Interp: ${state.fexElfArch}/${state.fexElfClass} | ${state.fexInterpreterHint}")
            appendLine("SDCardExec: ${state.nativeExecCheck} | ${state.sdcardNoExecInfo}")
            appendLine("InternalExec: ${state.internalExecCheck} | ${state.internalNoExecInfo}")
            appendLine("System: $nativeInfo")
            appendLine("JIT/ISA: ${jitCpuInfo.replace("\n", " | ")}")
            appendLine("GuestVA: ${guestVaInfo.replace("\n", " | ")}")
            appendLine("Vulkan: ${vulkanInfo.replace("\n", " | ")}")
            appendLine("PS4-VK: ${vulkanPs4Compat.replace("\n", " | ")}")
            appendLine("VkLoop: $vulkanLoopStats")
            appendLine("Audio: $audioInfo")
            appendLine("Gamepads: $gamepadCount")
            appendLine("RootFS: entries=${state.rootfsEntryCount}, size=${state.formattedRootfsSize()}, subdirs=${state.rootfsSubdirsPresent.joinToString(",")}")
            appendLine("SelectedPKG: $pkgSummary")
            appendLine("InspectedBIN: $binSummary")
        }
        probeLog.appendText("$block\n")
        return "[$stamp] Snapshot written to probe.log"
    }

    fun ensureAndInspect(pgps4Root: File, appFilesDir: File): FexRuntimeState {
        val pkgDir = File(pgps4Root, "pkg")
        val gamesDir = File(pgps4Root, "games")
        val extractedDir = File(pgps4Root, "extracted")
        val fexRoot = File(pgps4Root, "runtime/fex")
        val binDir = File(fexRoot, "bin")
        val rootfsDir = File(fexRoot, "rootfs")
        val configDir = File(fexRoot, "config")
        val logsDir = File(fexRoot, "logs")
        val internalBinDir = File(appFilesDir, "runtime/fex/bin")

        if (!pkgDir.exists()) pkgDir.mkdirs()
        if (!gamesDir.exists()) gamesDir.mkdirs()
        if (!extractedDir.exists()) extractedDir.mkdirs()
        if (!binDir.exists()) binDir.mkdirs()
        if (!rootfsDir.exists()) rootfsDir.mkdirs()
        if (!configDir.exists()) configDir.mkdirs()
        if (!logsDir.exists()) logsDir.mkdirs()
        if (!internalBinDir.exists()) internalBinDir.mkdirs()

        val defaultThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 16)
        val configFile = File(configDir, "fex_default.json")
        if (!configFile.exists() || configFile.length() == 0L) {
            try {
                configFile.writeText(buildDefaultConfigJson(defaultThreads, tsoEnabled = true, multiblockEnabled = true))
            } catch (_: Exception) {
            }
        }
        val activeThreads = readConfiguredThreads(configFile, defaultThreads)
        val tsoOn = readConfiguredBool(configFile, "tso_enabled", true)
        val multiblockOn = readConfiguredBool(configFile, "multiblock", true)
        val configText = if (configFile.exists() && configFile.length() > 0L) {
            try {
                configFile.readText().trim()
            } catch (_: Exception) {
                "Unable to read fex_default.json"
            }
        } else {
            "fex_default.json missing"
        }

        val fexBinary = File(binDir, "FEXLoader")
        if (fexBinary.exists() && !fexBinary.canExecute()) {
            try {
                fexBinary.setExecutable(true, false)
            } catch (_: Exception) {
            }
        }

        val internalBinary = File(internalBinDir, "FEXLoader")
        if (internalBinary.exists() && !internalBinary.canExecute()) {
            try {
                internalBinary.setExecutable(true, false)
            } catch (_: Exception) {
            }
        }

        val probeLog = File(logsDir, "probe.log")
        val fullLogText = if (probeLog.exists() && probeLog.length() > 0L) {
            probeLog.readText().trim().takeLast(3600)
        } else {
            "Probe not run yet."
        }
        val stderrLog = File(logsDir, "fex_stderr.log")
        val stderrText = if (stderrLog.exists() && stderrLog.length() > 0L) {
            stderrLog.readText().trim().takeLast(1800)
        } else {
            "fex_stderr.log empty."
        }
        val probeSummary = if (probeLog.exists() && probeLog.length() > 0L) {
            probeLog.readLines().lastOrNull { it.isNotBlank() }?.take(120) ?: "Log empty"
        } else {
            "Probe not run yet"
        }

        val rootfsEntries = rootfsDir.listFiles()?.size ?: 0
        val rootfsBytes = if (rootfsEntries > 0) measureDirectoryBytes(rootfsDir) else 0L
        val matchedSubdirs = COMMON_ROOTFS_DIRS.filter { sub ->
            File(rootfsDir, sub).exists()
        }
        val matchedKeyPaths = KEY_ROOTFS_PATHS.filter { rel ->
            File(rootfsDir, rel).exists()
        }
        val (elfArch, elfClass, interpHint) = inspectElfDetails(fexBinary)
        val execCheck = if (fexBinary.exists()) {
            NativeRuntimeBridge.checkExecutable(fexBinary.absolutePath)
        } else {
            "missing"
        }
        val internalExec = if (internalBinary.exists()) {
            NativeRuntimeBridge.checkExecutable(internalBinary.absolutePath)
        } else {
            "not staged"
        }
        val sdNoExec = NativeRuntimeBridge.checkMountNoExec(binDir.absolutePath)
        val intNoExec = NativeRuntimeBridge.checkMountNoExec(internalBinDir.absolutePath)
        val abis = Build.SUPPORTED_ABIS?.toList() ?: emptyList()

        return FexRuntimeState(
            supportedAbis = abis,
            isArm64Device = abis.contains("arm64-v8a"),
            pkgDirReady = pkgDir.exists() && pkgDir.isDirectory,
            fexConfigReady = configFile.exists() && configFile.length() > 0L,
            fexConfigContent = configText,
            configuredThreads = activeThreads,
            tsoEnabled = tsoOn,
            multiblockEnabled = multiblockOn,
            fexBinaryPresent = fexBinary.exists() && fexBinary.isFile && fexBinary.length() > 0L,
            fexBinaryExecutable = fexBinary.exists() && fexBinary.canExecute(),
            fexElfArch = elfArch,
            fexElfClass = elfClass,
            fexInterpreterHint = interpHint,
            nativeExecCheck = execCheck,
            sdcardNoExecInfo = sdNoExec,
            internalBinaryPresent = internalBinary.exists() && internalBinary.isFile && internalBinary.length() > 0L,
            internalExecCheck = internalExec,
            internalNoExecInfo = intNoExec,
            rootfsPresent = rootfsEntries > 0,
            rootfsEntryCount = rootfsEntries,
            rootfsSizeBytes = rootfsBytes,
            rootfsSubdirsPresent = matchedSubdirs,
            rootfsKeyPathsPresent = matchedKeyPaths,
            lastProbeSummary = probeSummary,
            fullProbeLog = fullLogText,
            fexStderrLogText = stderrText,
            fexDirPath = fexRoot.absolutePath
        )
    }

    fun runFexProbe(
        pgps4Root: File,
        appFilesDir: File,
        argFlag: String? = "--version",
        extraArg: String? = null,
        useInternalBinary: Boolean = false
    ): String {
        val fexRoot = File(pgps4Root, "runtime/fex")
        val rootfsDir = File(fexRoot, "rootfs")
        val configFile = File(fexRoot, "config/fex_default.json")
        val stderrFile = File(fexRoot, "logs/fex_stderr.log")
        val logsDir = File(fexRoot, "logs")
        if (!logsDir.exists()) logsDir.mkdirs()
        val probeLog = File(logsDir, "probe.log")
        val fexBinary = if (useInternalBinary) {
            File(appFilesDir, "runtime/fex/bin/FEXLoader")
        } else {
            File(fexRoot, "bin/FEXLoader")
        }
        val modeTag = if (useInternalBinary) "internal" else "sdcard"
        val stamp = nowStamp()

        if (!fexBinary.exists() || !fexBinary.isFile) {
            val msg = "[$stamp] Probe($modeTag) skipped: FEXLoader missing"
            probeLog.appendText("$msg\n")
            return msg
        }

        val threads = readConfiguredThreads(configFile, Runtime.getRuntime().availableProcessors().coerceIn(1, 16))
        val tsoOn = readConfiguredBool(configFile, "tso_enabled", true)
        val mbOn = readConfiguredBool(configFile, "multiblock", true)
        val execInfo = NativeRuntimeBridge.checkExecutable(fexBinary.absolutePath)
        val cmd = buildList {
            add(fexBinary.absolutePath)
            if (argFlag != null) add(argFlag)
            if (extraArg != null) add(extraArg)
        }
        val libPath = "${rootfsDir.absolutePath}/lib:${rootfsDir.absolutePath}/lib64:${rootfsDir.absolutePath}/usr/lib"
        val envMeta = "MODE=$modeTag T=$threads TSO=$tsoOn MB=$mbOn ROOTFS=${rootfsDir.absolutePath}"

        return try {
            val pb = ProcessBuilder(cmd)
                .directory(fexRoot)
                .redirectErrorStream(true)
            pb.environment()["FEX_APP_ROOTFS"] = rootfsDir.absolutePath
            pb.environment()["FEX_APP_CONFIG"] = configFile.absolutePath
            pb.environment()["FEX_LOG"] = stderrFile.absolutePath
            pb.environment()["FEX_THREADS"] = threads.toString()
            pb.environment()["FEX_TSOENABLED"] = if (tsoOn) "1" else "0"
            pb.environment()["FEX_MULTIBLOCK"] = if (mbOn) "1" else "0"
            pb.environment()["LD_LIBRARY_PATH"] = libPath

            val process = pb.start()
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            val output = process.inputStream.bufferedReader().use { it.readText().trim() }
            if (!finished) {
                process.destroyForcibly()
                val msg = "[$stamp] Probe($modeTag) timeout (>5s) [$execInfo]"
                probeLog.appendText("$msg\nEnv: $envMeta\n$output\n")
                msg
            } else {
                val code = process.exitValue()
                val exitDesc = describeExitCode(code)
                val firstLine = output.lineSequence().firstOrNull { it.isNotBlank() } ?: "no stdout"
                val label = listOfNotNull(argFlag, extraArg).joinToString(" ").ifEmpty { "no-args" }
                val msg = "[$stamp] $exitDesc [$modeTag/$label]: ${firstLine.take(65)}"
                probeLog.appendText("$msg\nEnv: $envMeta\nNativeExec: $execInfo\n$output\n")
                msg
            }
        } catch (e: Exception) {
            val msg = "[$stamp] Probe($modeTag) error: ${e.javaClass.simpleName}: ${e.message}"
            probeLog.appendText("$msg\nEnv: $envMeta\nNativeExec: $execInfo\n")
            msg
        }
    }

    fun installFexBinary(resolver: ContentResolver, uri: Uri, pgps4Root: File): Result<File> {
        return try {
            val binDir = File(pgps4Root, "runtime/fex/bin")
            if (!binDir.exists()) binDir.mkdirs()
            val target = File(binDir, "FEXLoader")
            resolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: return Result.failure(IllegalStateException("Cannot open selected binary stream"))
            target.setExecutable(true, false)
            Result.success(target)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun copyTreeToRootfs(resolver: ContentResolver, treeUri: Uri, pgps4Root: File): Result<Int> {
        return try {
            val rootfsDir = File(pgps4Root, "runtime/fex/rootfs")
            if (!rootfsDir.exists()) rootfsDir.mkdirs()
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val copied = copyDirectoryRecursive(resolver, treeUri, rootDocId, rootfsDir)
            Result.success(copied)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun copyDirectoryRecursive(
        resolver: ContentResolver,
        treeUri: Uri,
        docId: String,
        targetDir: File
    ): Int {
        var count = 0
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        resolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null,
            null,
            null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val childId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                val name = if (nameIdx >= 0) cursor.getString(nameIdx) else continue
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else ""
                val safeName = name.replace(Regex("[/\\\\]"), "_")
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    val subDir = File(targetDir, safeName)
                    if (!subDir.exists()) subDir.mkdirs()
                    count += copyDirectoryRecursive(resolver, treeUri, childId, subDir)
                } else {
                    val outFile = File(targetDir, safeName)
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    resolver.openInputStream(docUri)?.use { input ->
                        outFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    count += 1
                }
            }
        }
        return count
    }
}
