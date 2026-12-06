package com.ggtech.pgps4

import android.os.Build
import java.io.File

data class FexRuntimeState(
    val supportedAbis: List<String>,
    val isArm64Device: Boolean,
    val pkgDirReady: Boolean,
    val fexConfigReady: Boolean,
    val fexBinaryPresent: Boolean,
    val rootfsPresent: Boolean,
    val fexDirPath: String
) {
    fun statusLine(): String {
        val abi = if (isArm64Device) "ARM64:OK" else "ARM64:NO"
        val cfg = if (fexConfigReady) "Cfg:OK" else "Cfg:Missing"
        val bin = if (fexBinaryPresent) "FEX-Bin:OK" else "FEX-Bin:Missing"
        val rfs = if (rootfsPresent) "RootFS:OK" else "RootFS:Missing"
        return "$abi | $cfg | $bin | $rfs"
    }
}

object FexRuntimeManager {

    private const val DEFAULT_FEX_CONFIG = """{
  "arch": "arm64",
  "backend": "fex",
  "pkg_dir": "/sdcard/PGPS4/pkg",
  "rootfs_dir": "/sdcard/PGPS4/runtime/fex/rootfs",
  "fex_binary": "/sdcard/PGPS4/runtime/fex/bin/FEXLoader",
  "log_dir": "/sdcard/PGPS4/runtime/fex/logs"
}
"""

    fun ensureAndInspect(pgps4Root: File): FexRuntimeState {
        val pkgDir = File(pgps4Root, "pkg")
        val fexRoot = File(pgps4Root, "runtime/fex")
        val binDir = File(fexRoot, "bin")
        val rootfsDir = File(fexRoot, "rootfs")
        val configDir = File(fexRoot, "config")
        val logsDir = File(fexRoot, "logs")

        if (!pkgDir.exists()) pkgDir.mkdirs()
        if (!binDir.exists()) binDir.mkdirs()
        if (!rootfsDir.exists()) rootfsDir.mkdirs()
        if (!configDir.exists()) configDir.mkdirs()
        if (!logsDir.exists()) logsDir.mkdirs()

        val configFile = File(configDir, "fex_default.json")
        if (!configFile.exists()) {
            try {
                configFile.writeText(DEFAULT_FEX_CONFIG)
            } catch (_: Exception) {
            }
        }

        val fexBinary = File(binDir, "FEXLoader")
        val hasRootfsEntries = rootfsDir.exists() && ((rootfsDir.listFiles()?.isNotEmpty()) == true)
        val abis = Build.SUPPORTED_ABIS?.toList() ?: emptyList()

        return FexRuntimeState(
            supportedAbis = abis,
            isArm64Device = abis.contains("arm64-v8a"),
            pkgDirReady = pkgDir.exists() && pkgDir.isDirectory,
            fexConfigReady = configFile.exists() && configFile.length() > 0L,
            fexBinaryPresent = fexBinary.exists() && fexBinary.isFile,
            rootfsPresent = hasRootfsEntries,
            fexDirPath = fexRoot.absolutePath
        )
    }
}
