package com.ggtech.pgps4

import android.os.Build
import java.io.File

data class FexStatus(
    val supportedAbis: List<String>,
    val isArm64Device: Boolean,
    val pkgDirExists: Boolean,
    val runtimeConfigPresent: Boolean
) {
    fun summaryText(): String {
        val abiText = if (isArm64Device) "ARM64 Supported" else "Non-ARM64"
        val pkgText = if (pkgDirExists) "PKG Dir OK" else "PKG Dir Missing"
        val cfgText = if (runtimeConfigPresent) "FEX Config OK" else "FEX Config Missing"
        return "$abiText • $pkgText • $cfgText"
    }
}

object FexRuntimeCheck {
    fun inspectEnvironment(pgps4Root: File): FexStatus {
        val abis = Build.SUPPORTED_ABIS?.toList() ?: emptyList()
        val arm64 = abis.contains("arm64-v8a")
        val pkgDir = File(pgps4Root, "pkg")
        val fexConfig = File(pgps4Root, "runtime/fex/config/fex_default.json")
        return FexStatus(
            supportedAbis = abis,
            isArm64Device = arm64,
            pkgDirExists = pkgDir.exists() && pkgDir.isDirectory,
            runtimeConfigPresent = fexConfig.exists() && fexConfig.isFile
        )
    }
}
