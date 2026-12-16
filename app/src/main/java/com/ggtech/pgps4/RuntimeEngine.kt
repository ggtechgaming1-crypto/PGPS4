package com.ggtech.pgps4

import org.bachatas4.xserver.xserver.XKeycode

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.system.Os
import com.winlator.xenvironment.components.VortekRendererComponent
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

object RuntimeEngine {

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var shadLogTailerAlive: Boolean = false

    @Volatile
    private var vortekServer: VortekRendererComponent? = null
    private var audioServer: BachataAudioServer? = null

    @Volatile
    private var embeddedX11: EmbeddedX11Server? = null

    fun getRuntimeDir(context: Context): File =
        File(context.filesDir, "runtime").apply { mkdirs() }

    fun isRuntimeInstalled(context: Context): Boolean {
        val root = getRuntimeDir(context)
        return File(root, "bin/shadps4").exists()
    }

            data class ResolutionOption(val label: String, val width: Int, val height: Int)

    val resolutionOptions = listOf(
        ResolutionOption("360p", 640, 360),
        ResolutionOption("480p", 854, 480),
        ResolutionOption("540p", 960, 540),
        ResolutionOption("720p", 1280, 720),
        ResolutionOption("900p", 1600, 900),
        ResolutionOption("1080p", 1920, 1080)
    )

    fun getSavedResolution(context: Context): ResolutionOption {
        val p = context.getSharedPreferences("ggps4_game_configs", Context.MODE_PRIVATE)
        val legacy = context.getSharedPreferences("ggps4_prefs", Context.MODE_PRIVATE)
        val label = p.getString("global_resLabel", null) ?: legacy.getString("res_label", "540p")
        val base = resolutionOptions.firstOrNull { it.label == label } ?: resolutionOptions.first { it.label == "540p" }
        val w = p.getInt("global_internalScreenWidth", base.width).coerceIn(320, 3840)
        val h = p.getInt("global_internalScreenHeight", base.height).coerceIn(180, 2160)
        return resolutionOptions.firstOrNull { it.width == w && it.height == h }
            ?: ResolutionOption("${w}x$h", w, h)
    }

    private fun applyResolutionToShadPs4Config(runtimeRoot: File, width: Int, height: Int) {
        val targets = listOf(
            File(runtimeRoot, ".config/shadPS4/config.toml"),
            File(runtimeRoot, ".local/share/shadPS4/config.toml"),
            File(runtimeRoot, "user/config.toml")
        )
        for (cfg in targets) {
            try {
                if (!cfg.exists()) continue
                val lines = cfg.readLines()
                if (lines.size < 25) {
                    cfg.delete()
                    continue
                }
                var txt = cfg.readText()
                txt = Regex("""(?m)^screenWidth\s*=\s*\d+""").replace(txt, "screenWidth = $width")
                txt = Regex("""(?m)^screenHeight\s*=\s*\d+""").replace(txt, "screenHeight = $height")
                txt = Regex("""(?m)^readbacksMode\s*=\s*\d+""").replace(txt, "readbacksMode = 0")
                txt = Regex("""(?m)^logSync\s*=\s*(?:true|false)""").replace(txt, "logSync = false")
                cfg.writeText(txt)
            } catch (_: Exception) {}
        }
    }

    fun getVortekMemoryMb(context: Context): Int {
        val prefs = context.getSharedPreferences("ggps4_prefs", Context.MODE_PRIVATE)
        return prefs.getInt("vortek_vram_mb", 6144).coerceIn(1024, 16384)
    }

    fun setVortekMemoryMb(context: Context, mb: Int) {
        val prefs = context.getSharedPreferences("ggps4_prefs", Context.MODE_PRIVATE)
        prefs.edit().putInt("vortek_vram_mb", mb.coerceIn(1024, 16384)).apply()
    }

    fun getDriverMode(context: Context): String {
        return context.getSharedPreferences("ggps4_prefs", Context.MODE_PRIVATE)
            .getString("driver_mode", "turnip") ?: "turnip"
    }

    fun setDriverMode(context: Context, mode: String) {
        context.getSharedPreferences("ggps4_prefs", Context.MODE_PRIVATE)
            .edit().putString("driver_mode", mode).apply()
    }

    fun getInstalledTurnipDriver(context: Context): File? {
        GameConfigManager.getActiveTurnipFile(context)?.let { return it }
        val turnipDir = File(getRuntimeDir(context), "turnip")
        val so = turnipDir.listFiles()?.firstOrNull { it.name.endsWith(".so") && it.length() > 1024 }
        if (so != null) return so

        val searchDirs = listOf(
            File("/storage/emulated/0/Download/Telegram"),
            File("/storage/emulated/0/Download")
        )
        for (dir in searchDirs) {
            if (!dir.exists() || !dir.canRead()) continue
            val zipFile = dir.listFiles()
                ?.filter {
                    it.isFile && it.name.endsWith(".zip", ignoreCase = true) &&
                        it.length() in 500_000L..60_000_000L &&
                        (it.name.contains("turnip", true) ||
                            it.name.contains("gen8", true) ||
                            it.name.contains("adreno", true) ||
                            it.name.contains("freedreno", true))
                }
                ?.maxByOrNull { it.lastModified() }
            if (zipFile != null) {
                try {
                    FileInputStream(zipFile).use { fis ->
                        installTurnipFromStream(context, fis) {}
                    }
                    return turnipDir.listFiles()?.firstOrNull { it.name.endsWith(".so") }
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    fun installTurnipFromStream(
        context: Context,
        input: InputStream,
        onProgress: (String) -> Unit
    ): Result<String> = runCatching {
        val turnipDir = File(getRuntimeDir(context), "turnip").apply {
            deleteRecursively()
            mkdirs()
        }
        var extractedName: String? = null
        ZipInputStream(BufferedInputStream(input)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.endsWith(".so")) {
                    val baseName = File(entry.name).name
                    val outFile = File(turnipDir, baseName)
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                    outFile.setExecutable(true, false)
                    extractedName = baseName
                    break
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        val finalName = extractedName ?: throw IllegalStateException("No .so Vulkan driver found in Turnip ZIP")
        onProgress("Turnip driver ready: $finalName")
        finalName
    }

    fun installRuntimeFromStream(
        context: Context,
        input: InputStream,
        onProgress: (String) -> Unit
    ): Result<Unit> = runCatching {
        val targetDir = getRuntimeDir(context)
        val savedTurnip = File(targetDir, "turnip").listFiles()?.firstOrNull { it.name.endsWith(".so") }
        val turnipBackup = savedTurnip?.readBytes()
        val turnipName = savedTurnip?.name

        onProgress("Cleaning old runtime files...")
        targetDir.deleteRecursively()
        targetDir.mkdirs()

        if (turnipBackup != null && turnipName != null) {
            val restored = File(targetDir, "turnip/$turnipName").apply { parentFile?.mkdirs() }
            restored.writeBytes(turnipBackup)
            restored.setExecutable(true, false)
        }

        val symlinks = mutableListOf<Pair<File, String>>()
        ZipInputStream(BufferedInputStream(input)).use { zis ->
            var entry = zis.nextEntry
            var count = 0
            while (entry != null) {
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalPath.startsWith(targetDir.canonicalPath)) {
                    throw SecurityException("Invalid zip path: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    if (entry.name.endsWith(".symlink")) {
                        val linkTarget = zis.readBytes().toString(Charsets.UTF_8).trim()
                        val realLink = File(outFile.parentFile, outFile.name.removeSuffix(".symlink"))
                        symlinks.add(realLink to linkTarget)
                    } else {
                        FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                        outFile.setExecutable(true, false)
                    }
                }
                count++
                if (count % 150 == 0) onProgress("Extracting runtime files ($count)...")
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        for ((linkFile, target) in symlinks) {
            try {
                if (linkFile.exists()) linkFile.delete()
                Os.symlink(target, linkFile.absolutePath)
            } catch (_: Exception) {
            }
        }
        ensureRuntimeLinks(context, targetDir)
        patchHostSeccompSyscalls(targetDir)
        patchHostIdentityChecks(targetDir)
        onProgress("Runtime ready.")
    }

    fun importRuntimeZip(
        context: Context,
        zipUri: Uri,
        onProgress: (String) -> Unit
    ) {
        val input = context.contentResolver.openInputStream(zipUri)
            ?: throw IllegalStateException("Cannot open selected runtime.zip")
        installRuntimeFromStream(context, input, onProgress).getOrThrow()
    }


    private fun patchHostIdentityChecks(runtimeRoot: File): String {
        val target = File(runtimeRoot, "host/shadps4-arm64-fex")
        if (!target.exists() || !target.isFile) return "IdentityPatch: missing"
        return try {
            val bytes = target.readBytes()
            val needle = "host identity check failed".toByteArray(Charsets.US_ASCII)
            var strOff = -1
            outer@ for (i in 0..(bytes.size - needle.size)) {
                for (j in needle.indices) {
                    if (bytes[i + j] != needle[j]) continue@outer
                }
                strOff = i
                break
            }
            if (strOff < 0) return "IdentityPatch: not-needed"

            fun readU32(off: Int): Long {
                return (bytes[off].toLong() and 0xFFL) or
                    ((bytes[off + 1].toLong() and 0xFFL) shl 8) or
                    ((bytes[off + 2].toLong() and 0xFFL) shl 16) or
                    ((bytes[off + 3].toLong() and 0xFFL) shl 24)
            }
            fun writeU32(off: Int, value: Long) {
                bytes[off] = (value and 0xFFL).toByte()
                bytes[off + 1] = ((value shr 8) and 0xFFL).toByte()
                bytes[off + 2] = ((value shr 16) and 0xFFL).toByte()
                bytes[off + 3] = ((value shr 24) and 0xFFL).toByte()
            }

            var patched = 0
            var alreadyPatched = 0
            val seen = HashSet<Int>()

            fun tryPatchPrologue(p: Int): Boolean {
                if (p < 0 || p + 16 > bytes.size || p in seen) return false
                if (readU32(p + 4) != 0xA9037BFDL ||
                    readU32(p + 8) != 0xF90023F3L ||
                    readU32(p + 12) != 0x9100C3FDL
                ) return false
                val first = readU32(p)
                if (first == 0xD10143FFL) {
                    writeU32(p, 0xD65F03C0L)
                    seen.add(p)
                    patched++
                    return true
                }
                if (first == 0xD65F03C0L) {
                    seen.add(p)
                    alreadyPatched++
                    return true
                }
                return false
            }

            val targetPage = strOff.toLong() and -0x1000L
            val targetPageOff = strOff.toLong() and 0xFFFL
            val scanLimit = minOf(bytes.size - 8, 0x2200000)
            var off = 0
            while (off < scanLimit) {
                val insn = readU32(off)
                if ((insn and 0x9F000000L) == 0x90000000L) {
                    val immlo = (insn shr 29) and 0x3L
                    val immhi = (insn shr 5) and 0x7FFFFL
                    var imm = (immhi shl 2) or immlo
                    if ((imm and (1L shl 20)) != 0L) imm -= (1L shl 21)
                    val page = (off.toLong() and -0x1000L) + (imm shl 12)
                    if (page == targetPage) {
                        val rd = insn and 0x1FL
                        val nxt = readU32(off + 4)
                        if ((nxt and 0xFFC00000L) == 0x91000000L) {
                            val addImm = (nxt shr 10) and 0xFFFL
                            val rn = (nxt shr 5) and 0x1FL
                            if (rn == rd && addImm == targetPageOff) {
                                var back = off - 4
                                val minBack = maxOf(0, off - 0x100)
                                while (back >= minBack) {
                                    if (tryPatchPrologue(back)) break
                                    back -= 4
                                }
                            }
                        }
                    }
                }
                off += 4
            }

            // Direct signature-verified prologue pass (fixes already-touched binary without clearing data)
            val knownPrologues = intArrayOf(
                0x713304, 0x716074, 0x717d78, 0x719a7c, 0x71b780,
                0x71d484, 0x71f188, 0x720e8c, 0x722b90, 0x724894, 0x15fa5bc
            )
            for (p in knownPrologues) {
                tryPatchPrologue(p)
            }

            if (patched > 0) {
                target.writeBytes(bytes)
                target.setExecutable(true, false)
            }
            "IdentityPatch: $patched (cached:$alreadyPatched)"
        } catch (e: Exception) {
            "IdentityPatch: err(${e.message})"
        }
    }

    private fun patchHostSeccompSyscalls(runtimeRoot: File): String {
        val targets = listOf(
            File(runtimeRoot, "host/libc.so.6"),
            File(runtimeRoot, "host/ld-linux-aarch64.so.1")
        )
        val blockedMovs = setOf(
            0xd2800b88.toInt(),
            0xd28024a8.toInt(),
            0xd2803528.toInt(),
            0xd2803648.toInt(),
            0xd2803668.toInt(),
            0xd28036a8.toInt(),
            0xd28036e8.toInt()
        )
        val svc0 = 0xd4000001.toInt()
        val movX0NegEnosys = 0x928004a0.toInt()
        val report = mutableListOf<String>()

        for (file in targets) {
            if (!file.exists() || !file.isFile) continue
            try {
                val bytes = file.readBytes()
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val wordCount = bytes.size / 4
                var patched = 0

                for (i in 0 until wordCount) {
                    val insn = buf.getInt(i * 4)
                    if (insn in blockedMovs) {
                        val maxWord = minOf(wordCount - 1, i + 8)
                        for (j in (i + 1)..maxWord) {
                            if (buf.getInt(j * 4) == svc0) {
                                buf.putInt(j * 4, movX0NegEnosys)
                                patched++
                                break
                            }
                        }
                    }
                }
                if (patched > 0) {
                    file.writeBytes(bytes)
                    file.setExecutable(true, false)
                    report.add("${file.name}=$patched")
                }
            } catch (e: Exception) {
                report.add("${file.name}=ERR(${e.message})")
            }
        }
        return if (report.isEmpty()) "0" else report.joinToString(", ")
    }

    private fun installBundledShadPs4(context: Context, runtimeRoot: File): String {
        val binDir = File(runtimeRoot, "bin").apply { mkdirs() }
        val dstBin = File(binDir, "shadps4")
        val stampFile = File(binDir, "shadps4.sha256")
        return try {
            val expectedSha = context.assets.open("shadps4/shadps4.sha256").bufferedReader().use { it.readText().trim() }
            val currentSha = if (stampFile.exists()) stampFile.readText().trim() else ""
            if (dstBin.exists() && expectedSha.isNotEmpty() && currentSha == expectedSha) {
                dstBin.setExecutable(true, false)
                "Updated shadPS4 (FIOS2 LLE+HLE ready)"
            } else {
                val tmpBin = File(binDir, "shadps4.tmp")
                context.assets.open("shadps4/shadps4.zbin").use { raw ->
                    java.util.zip.GZIPInputStream(raw).use { gz ->
                        FileOutputStream(tmpBin).use { out ->
                            gz.copyTo(out, 65536)
                        }
                    }
                }
                tmpBin.setExecutable(true, false)
                if (dstBin.exists()) dstBin.delete()
                tmpBin.renameTo(dstBin)
                dstBin.setExecutable(true, false)
                stampFile.writeText(expectedSha)
                "Upgraded shadPS4 core (${dstBin.length() / (1024 * 1024)} MB, FIOS2 LLE+HLE)"
            }
        } catch (e: Exception) {
            "Bundled shadPS4 skipped (${e.message})"
        }
    }

    fun ensurePs4UserDirectories(runtimeRoot: File) {
        val dirs = listOf(
            "user/home/1000/savedata",
            "user/home/1000/trophy",
            "user/savedata",
            "user/trophy",
            "user/sys_modules",
            "user/fonts",
            "user/log",
            ".local/share/shadPS4/sys_modules",
            ".local/share/shadPS4/user/savedata",
            ".local/share/shadPS4/user/trophy",
            ".local/share/shadPS4/fonts",
            ".config/shadPS4",
            ".cache/shadPS4/shaders",
            "bin/user/sys_modules",
            "bin/user/log",
            "etc/ssl/certs",
            "etc/fonts",
            "usr/share/fonts/truetype"
        )
        for (rel in dirs) {
            try { File(runtimeRoot, rel).mkdirs() } catch (_: Exception) {}
        }
        try { File("/storage/emulated/0/PGPS4/sys_modules").mkdirs() } catch (_: Exception) {}
    }

    fun installBundledFontsAndCerts(context: Context, runtimeRoot: File): Pair<Int, Boolean> {
        var fontCount = 0
        val fontTargets = listOf(
            File(runtimeRoot, "usr/share/fonts/truetype").apply { mkdirs() },
            File(runtimeRoot, "user/fonts").apply { mkdirs() },
            File(runtimeRoot, ".local/share/shadPS4/fonts").apply { mkdirs() }
        )
        try {
            val bundledFonts = context.assets.list("fonts")?.filter {
                it.endsWith(".ttf", true) || it.endsWith(".otf", true)
            } ?: emptyList()
            for (name in bundledFonts) {
                val bytes = context.assets.open("fonts/$name").use { it.readBytes() }
                for (dir in fontTargets) {
                    val out = File(dir, name)
                    if (!out.exists() || out.length() != bytes.size.toLong()) {
                        out.writeBytes(bytes)
                    }
                }
                fontCount++
            }
            val fontsConf = File(runtimeRoot, "etc/fonts/fonts.conf").apply { parentFile?.mkdirs() }
            fontsConf.writeText(
                """<?xml version="1.0"?>
<!DOCTYPE fontconfig SYSTEM "fonts.dtd">
<fontconfig>
  <dir>${File(runtimeRoot, "usr/share/fonts/truetype").absolutePath}</dir>
  <dir>${File(runtimeRoot, "user/fonts").absolutePath}</dir>
  <cachedir>${File(runtimeRoot, ".cache/fontconfig").apply { mkdirs() }.absolutePath}</cachedir>
</fontconfig>
"""
            )
        } catch (_: Exception) {}

        var certOk = false
        try {
            val certOut = File(runtimeRoot, "etc/ssl/certs/ca-certificates.crt").apply { parentFile?.mkdirs() }
            val certBytes = context.assets.open("certs/ca-certificates.crt").use { it.readBytes() }
            if (!certOut.exists() || certOut.length() != certBytes.size.toLong()) {
                certOut.writeBytes(certBytes)
            }
            certOk = certOut.exists() && certOut.length() > 1024L
        } catch (_: Exception) {
            val existing = File(runtimeRoot, "etc/ssl/certs/ca-certificates.crt")
            certOk = existing.exists() && existing.length() > 1024L
        }
        return Pair(fontCount, certOk)
    }

    private fun ensureDefaultShadPs4Config(runtimeRoot: File, width: Int, height: Int) {
        val defaultToml = """[General]
isPS4Pro = false
isDevKit = false
isFullscreen = true
fullscreenMode = "Borderless"
isShowSplash = false
logFilter = ""
logType = "async"
logSync = false
userName = "PGPS4"
updateChannel = "Release"
showChangelog = false
isTrophyPopupDisabled = true
trophyNotificationDuration = 6.0

[Input]
cursorState = 1
cursorHideTimeout = 5
useSpecialPad = false
specialPadClass = 1
isMotionControlsEnabled = false

[Audio]
audio_backend = "SDL"

[GPU]
screenWidth = $width
screenHeight = $height
nullGpu = false
copyGPUBuffers = false
readbacks = false
readbacksMode = 0
vblankDivider = 1
dumpShaders = false
patchShaders = false

[Vulkan]
gpuId = -1
vkValidation = false
vkValidationCore = false
vkValidationSync = false
vkValidationGpu = false
rdocEnable = false
pipelineCacheEnable = true
pipelineCacheArchive = false

[Debug]
DebugDump = false
CollectShader = false
CopyGPUCmdBuffers = false
"""
        val targets = listOf(
            File(runtimeRoot, ".config/shadPS4/config.toml"),
            File(runtimeRoot, ".local/share/shadPS4/config.toml"),
            File(runtimeRoot, "user/config.toml")
        )
        for (cfg in targets) {
            try {
                if (!cfg.exists() || cfg.readLines().size < 25) {
                    cfg.parentFile?.mkdirs()
                    cfg.writeText(defaultToml)
                }
            } catch (_: Exception) {}
        }
    }

    fun stageAllSysModules(runtimeRoot: File, gameRootDir: File?, patchDir: File?): List<String> {
        val sysModTargets = listOf(
            File(runtimeRoot, ".local/share/shadPS4/sys_modules"),
            File(runtimeRoot, "user/sys_modules"),
            File(runtimeRoot, "bin/user/sys_modules")
        )
        val sources = listOfNotNull(
            File("/storage/emulated/0/PGPS4/sys_modules"),
            File("/storage/emulated/0/PGPS4/vfs/system/common/lib"),
            File("/storage/emulated/0/PGPS4/vfs/system/priv/lib"),
            gameRootDir?.let { File(it, "sce_module") },
            patchDir?.let { File(it, "sce_module") }
        )
        val staged = linkedSetOf<String>()
        for (srcDir in sources) {
            if (!srcDir.isDirectory) continue
            val modFiles = srcDir.listFiles { f ->
                f.isFile && (f.name.endsWith(".sprx", true) || f.name.endsWith(".prx", true))
            } ?: emptyArray()
            for (mod in modFiles) {
                for (dstDir in sysModTargets) {
                    try {
                        dstDir.mkdirs()
                        val dst = File(dstDir, mod.name)
                        if (!dst.exists() || dst.length() != mod.length()) {
                            mod.copyTo(dst, overwrite = true)
                        }
                    } catch (_: Exception) {}
                }
                staged.add(mod.name)
            }
        }
        return staged.toList()
    }

    fun getInbuiltChecklist(context: Context): List<String> {
        val runtimeRoot = getRuntimeDir(context)
        val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
        val hasCore = File(runtimeRoot, "bin/shadps4").exists() || File(runtimeRoot, "host/shadps4-arm64-fex").exists()
        val hasRuntimeZip = listOf(
            File("/storage/emulated/0/PGPS4/runtime.zip"),
            File("/storage/emulated/0/Download/runtime.zip")
        ).any { it.exists() && it.length() > 10_000_000L }
        val hasVortekSrv = File(nativeLibDir, "libvortekrenderer.so").exists()
        val hasHostLoader = File(nativeLibDir, "libbachata_host_loader.so").exists()
        val hasXServer = File(nativeLibDir, "libbachata_xserver.so").exists()
        val bundledFonts = try { context.assets.list("fonts")?.size ?: 0 } catch (_: Exception) { 0 }
        val hasBundledCert = try { context.assets.open("certs/ca-certificates.crt").use { it.available() > 0 } } catch (_: Exception) { false }
        val drvMode = getDriverMode(context)
        val turnips = GameConfigManager.listTurnipDrivers(context)
        val activeTurnip = GameConfigManager.getActiveTurnipFile(context)?.parentFile?.let { d ->
            val nf = File(d, "name.txt")
            if (nf.exists()) nf.readText().trim() else d.name
        } ?: "None"
        val res = getSavedResolution(context)
        val vram = getVortekMemoryMb(context)
        val modCount = listOf(
            File("/storage/emulated/0/PGPS4/sys_modules"),
            File("/storage/emulated/0/PGPS4/vfs/system/common/lib"),
            File("/storage/emulated/0/PGPS4/vfs/system/priv/lib"),
            File(runtimeRoot, "user/sys_modules")
        ).flatMap { d ->
            d.listFiles { f -> f.isFile && (f.name.endsWith(".sprx", true) || f.name.endsWith(".prx", true)) }?.map { it.name.lowercase() } ?: emptyList()
        }.distinct().size

        return listOf(
            "[${if (hasCore) "OK" else if (hasRuntimeZip) "AUTO" else "MISSING"}] Core: ${if (hasCore) "shadps4-arm64-fex Ready" else if (hasRuntimeZip) "runtime.zip ready to auto-extract" else "Import runtime.zip"}",
            "[${if (hasVortekSrv && hasHostLoader && hasXServer) "OK" else "MISSING"}] Native Bridge: Vortek=${if (hasVortekSrv) "OK" else "NO"} | Loader=${if (hasHostLoader) "OK" else "NO"} | X11=${if (hasXServer) "OK" else "NO"}",
            "[OK] GPU Driver: ${if (drvMode == "system") "System Adreno Vulkan" else "Turnip ($activeTurnip)"} (${turnips.size} Turnip installed)",
            "[${if (bundledFonts > 0) "OK" else "MISSING"}] System Fonts: $bundledFonts inbuilt TTF | SSL Certs: ${if (hasBundledCert) "OK" else "MISSING"}",
            "[OK] Config & Target: ${res.label} (${res.width}x${res.height}) | VRAM: ${vram}MB | sys_modules: $modCount (.sprx/.prx)"
        )
    }

    fun getInbuiltStatusSummary(context: Context): String {
        val runtimeRoot = getRuntimeDir(context)
        val hasCore = File(runtimeRoot, "bin/shadps4").exists() || File(runtimeRoot, "host/shadps4-arm64-fex").exists()
        val drvMode = getDriverMode(context)
        val drvLabel = if (drvMode == "system") "SystemVK" else "Turnip"
        val res = getSavedResolution(context)
        val fonts = try { context.assets.list("fonts")?.size ?: 0 } catch (_: Exception) { 0 }
        val certs = try { context.assets.open("certs/ca-certificates.crt").use { true } } catch (_: Exception) { false }
        return "Core:${if (hasCore) "OK" else "AutoZip"} | Drv:$drvLabel | ${res.label} | ${getVortekMemoryMb(context)}MB | Fonts:$fonts | Cert:${if (certs) "OK" else "NO"}"
    }

    private fun installBundledVortekClient(context: Context, runtimeRoot: File): File {
        val hostLibDir = File(runtimeRoot, "host/lib").apply { mkdirs() }
        val vortekSo = File(hostLibDir, "libvulkan_vortek.so")
        try {
            context.assets.open("vortek/libvulkan_vortek.so").use { input ->
                FileOutputStream(vortekSo).use { output -> input.copyTo(output) }
            }
            vortekSo.setExecutable(true, false)
        } catch (_: Exception) {
        }

        val icdFile = File(runtimeRoot, "host/vulkan/icd.d/vortek.json").apply {
            parentFile?.mkdirs()
        }
        icdFile.writeText(
            """
            {
              "file_format_version": "1.0.0",
              "ICD": {
                "library_path": "${vortekSo.absolutePath}",
                "api_version": "1.3.0"
              }
            }
            """.trimIndent()
        )
        return icdFile
    }

    private fun ensureRuntimeLinks(context: Context, runtimeRoot: File) {
        val hostDir = File(runtimeRoot, "host")
        val libX64Dir = File(runtimeRoot, "lib/x86_64-linux-gnu")
        val lib64Dir = File(runtimeRoot, "lib64").apply { mkdirs() }

        val hostLinks = mapOf(
            "libX11.so.6" to "libX11.so.6.4.0",
            "libX11.so" to "libX11.so.6",
            "libXau.so.6" to "libXau.so.6.0.0",
            "libXdmcp.so.6" to "libXdmcp.so.6.0.0",
            "libXext.so.6" to "libXext.so.6.4.0",
            "libXfixes.so.3" to "libXfixes.so.3.1.0",
            "libXi.so.6" to "libXi.so.6.1.0",
            "libXrandr.so.2" to "libXrandr.so.2.2.0",
            "libXrender.so.1" to "libXrender.so.1.3.0",
            "libXcursor.so.1" to "libXcursor.so.1.0.2",
            "libXss.so.1" to "libXss.so.1.0.0",
            "libX11-xcb.so.1" to "libX11-xcb.so.1.0.0"
        )
        for ((linkName, targetName) in hostLinks) {
            val link = File(hostDir, linkName)
            val target = File(hostDir, targetName)
            if (!link.exists() && target.exists()) {
                try { Os.symlink(targetName, link.absolutePath) } catch (_: Exception) {}
            }
        }

        val ld64 = File(lib64Dir, "ld-linux-x86-64.so.2")
        if (!ld64.exists() && File(libX64Dir, "ld-linux-x86-64.so.2").exists()) {
            try { Os.symlink("../lib/x86_64-linux-gnu/ld-linux-x86-64.so.2", ld64.absolutePath) } catch (_: Exception) {}
        }
        val vkSo = File(libX64Dir, "libvulkan.so.1")
        if (!vkSo.exists() && File(libX64Dir, "libvulkan.so.1.4.350").exists()) {
            try { Os.symlink("libvulkan.so.1.4.350", vkSo.absolutePath) } catch (_: Exception) {}
        }
        val binDir = File(runtimeRoot, "bin").apply { mkdirs() }
        val zenityShim = File(binDir, "zenity")
        zenityShim.writeText("#!/system/bin/sh\necho \"[shadPS4-Dialog] $@\" >&2\nexit 0\n")
        zenityShim.setExecutable(true, false)
        installBundledVortekClient(context, runtimeRoot)
    }

    fun sendKey(keycode: XKeycode, pressed: Boolean) {
        val srv = embeddedX11 ?: return
        if (pressed) srv.injectKeyPress(keycode) else srv.injectKeyRelease(keycode)
    }


    fun ensureExternalRuntimeImported(context: Context, onLog: (String) -> Unit) {
        val runtimeRoot = getRuntimeDir(context)
        val shadBin = File(runtimeRoot, "bin/shadps4")
        val fexHostBin = File(runtimeRoot, "host/shadps4-arm64-fex")
        if (!shadBin.exists() && !fexHostBin.exists()) {
            val candidates = listOf(
                File("/storage/emulated/0/PGPS4/runtime.zip"),
                File("/storage/emulated/0/Download/runtime.zip"),
                File("/storage/emulated/0/Download/Telegram/runtime.zip")
            )
            val foundZip = candidates.firstOrNull { it.exists() && it.isFile && it.length() > 10_000_000L }
            if (foundZip != null) {
                onLog("[PGPS4] Found ${foundZip.absolutePath} (${foundZip.length() / (1024 * 1024)} MB), extracting & patching seccomp...")
                try {
                    FileInputStream(foundZip).use { fis ->
                        installRuntimeFromStream(context, fis) { msg -> onLog("[PGPS4-RT] $msg") }.getOrThrow()
                    }
                } catch (e: Exception) {
                    onLog("[PGPS4-RT] Auto-extract error: ${e.message}")
                }
            }
        }
        if (!shadBin.exists() && fexHostBin.exists()) {
            shadBin.parentFile?.mkdirs()
            try {
                Os.symlink(fexHostBin.absolutePath, shadBin.absolutePath)
            } catch (_: Exception) {
                try {
                    fexHostBin.copyTo(shadBin, overwrite = true)
                } catch (_: Exception) {}
            }
            shadBin.setExecutable(true, false)
        }
    }

    fun launchGame(
        context: Context,
        game: Ps4Game,
        patchDirPath: String? = null,
        onLog: (String) -> Unit,
        onFrameReady: (Bitmap) -> Unit = {},
        onExit: (Int) -> Unit
    ) {
        stopGame()
        ensureExternalRuntimeImported(context, onLog)
        val runtimeRoot = getRuntimeDir(context)
        ensureRuntimeLinks(context, runtimeRoot)
        val patchSummary = patchHostSeccompSyscalls(runtimeRoot) + " | " + patchHostIdentityChecks(runtimeRoot)
        val vortekIcd = installBundledVortekClient(context, runtimeRoot)
        val shadCoreStatus = installBundledShadPs4(context, runtimeRoot)
        val installedTurnip = getInstalledTurnipDriver(context)
        val turnipDriver = if (getDriverMode(context) == "turnip") installedTurnip else null

        if (!File(runtimeRoot, "host/libuuid.so.1").exists()) {
            try {
                onLog("[GGPS4] Extracting bundled BachataS4 ARM64+FEX runtime...")
                context.assets.open("runtime/runtime.zip").use { raw ->
                    java.util.zip.ZipInputStream(java.io.BufferedInputStream(raw)).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            val outFile = File(runtimeRoot, entry.name)
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos -> zis.copyTo(fos, 65536) }
                                if (entry.name.startsWith("bin/") || entry.name.startsWith("host/")) {
                                    outFile.setExecutable(true, false)
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }
                onLog("[GGPS4] Bundled runtime extracted.")
            } catch (e: Exception) {
                onLog("[GGPS4] Bundled runtime extract error: ${e.message}")
            }
        }
        val shadps4Bin = File(runtimeRoot, "bin/shadps4")
        val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
        val hostLoader = File(nativeLibDir, "libbachata_host_loader.so")
        val seccompShim = File(nativeLibDir, "libggps4_seccomp.so")

        if (!shadps4Bin.exists()) {
            onLog("[ERROR] Missing bin/shadps4. Import runtime.zip first.")
            onExit(-1)
            return
        }
        if (!hostLoader.exists()) {
            onLog("[ERROR] Missing libbachata_host_loader.so in nativeLibraryDir.")
            onExit(-2)
            return
        }

        shadps4Bin.setExecutable(true, false)

        val res = getSavedResolution(context)
        ensurePs4UserDirectories(runtimeRoot)
        applyResolutionToShadPs4Config(runtimeRoot, res.width, res.height)
        onLog("[GGPS4] Target Resolution: ${res.label} (${res.width}x${res.height})")
        val output = GameConfigManager.loadConfig(context, "global")
        val x11Server = EmbeddedX11Server(output.windowWidth, output.windowHeight, onLog)
        val x11Display = x11Server.start()
        embeddedX11 = x11Server
        val socketFile = File(context.filesDir, "vortek.sock")
        val renderer = VortekRendererComponent(
            socketFile = socketFile,
            nativeLibDir = nativeLibDir.absolutePath,
            turnipDriverPath = turnipDriver?.absolutePath,
            surfaceWidth = output.windowWidth,
            surfaceHeight = output.windowHeight,
            maxDeviceMemoryMb = getVortekMemoryMb(context),
            onLog = onLog,
            onFrameReady = onFrameReady
        )
        vortekServer = renderer
        renderer.start()

        val hostLibDir = "${File(runtimeRoot, "host").absolutePath}:${File(runtimeRoot, "host/lib").absolutePath}"
        val x64LibDirs = listOf(
            File(runtimeRoot, "lib/x86_64-linux-gnu").absolutePath,
            File(runtimeRoot, "lib64").absolutePath
        ).joinToString(":")

        val cmd = mutableListOf(
            hostLoader.absolutePath,
            "--library-path",
            hostLibDir
        )
        // seccompShim disabled for Native ARM64 + FEX
        cmd.add(shadps4Bin.absolutePath)
        cmd.add(game.ebootFile.absolutePath)

        Thread {
            try {
                onLog("[GGPS4] Seccomp: $patchSummary | Turnip: ${turnipDriver?.name ?: "System Vulkan"}")
                onLog("[GGPS4] Core: $shadCoreStatus")
                val resolvedPatch = SfoParser.findMatchingPatch(game, patchDirPath)
                onLog("[GGPS4-PATCH] Game Folder: ${game.gameDir.absolutePath} (TITLE_ID=${game.titleId}, VER=${game.appVer.ifBlank { "base" }})")
                onLog("[GGPS4-PATCH] Configured Patch Folder: ${patchDirPath?.ifBlank { "Auto" } ?: "Auto"}")
                if (resolvedPatch != null) {
                    onLog("[GGPS4-PATCH] Active Patch Matched: ${resolvedPatch.patchDir.absolutePath} (VER=${resolvedPatch.appVer.ifBlank { "unknown" }}, eboot=${if (resolvedPatch.hasEboot) "YES" else "NO"}, sce_sys=${if (resolvedPatch.hasSceSys) "YES" else "NO"})")
                } else {
                    onLog("[GGPS4-PATCH] No matching patch found for ${game.titleId} — launching base game")
                }

                val gameRootDir = game.ebootFile.parentFile
                val gameSceModDir = if (gameRootDir != null) File(gameRootDir, "sce_module") else null
                val sysModTargets = listOf(
                    File(runtimeRoot, ".local/share/shadPS4/sys_modules"),
                    File(runtimeRoot, "user/sys_modules"),
                    File(runtimeRoot, "bin/user/sys_modules")
                )
                val stagedMods = mutableListOf<String>()
                if (gameSceModDir != null && gameSceModDir.isDirectory) {
                    val prxFiles = gameSceModDir.listFiles { f -> f.isFile && f.name.endsWith(".prx", ignoreCase = true) } ?: emptyArray()
                    for (prx in prxFiles) {
                        for (dstDir in sysModTargets) {
                            try {
                                dstDir.mkdirs()
                                val dstFile = File(dstDir, prx.name)
                                if (!dstFile.exists() || dstFile.length() != prx.length()) {
                                    prx.copyTo(dstFile, overwrite = true)
                                }
                            } catch (_: Exception) {}
                        }
                        stagedMods.add(prx.name)
                    }
                }
                onLog("[GGPS4] Staged LLE sys_modules: " + if (stagedMods.isEmpty()) "none" else stagedMods.joinToString(", "))
                onLog("[GGPS4] Booting ${game.title} (${game.titleId}) via Native ARM64 + FEX + Vortek...")
                val pb = ProcessBuilder(cmd)
                    .directory(runtimeRoot)
                    .redirectErrorStream(true)
                val env = pb.environment()
                File(runtimeRoot, ".local/share/shadPS4").mkdirs()
                File(runtimeRoot, ".config/shadPS4").mkdirs()
                File(runtimeRoot, ".cache/shadPS4").mkdirs()
                env["HOME"] = runtimeRoot.absolutePath
                env["XDG_DATA_HOME"] = File(runtimeRoot, ".local/share").absolutePath
                env["XDG_CONFIG_HOME"] = File(runtimeRoot, ".config").absolutePath
                env["XDG_CACHE_HOME"] = File(runtimeRoot, ".cache").absolutePath
                env["GLIBC_TUNABLES"] = "glibc.pthread.rseq=0"
                env["GGPS4_RUNTIME_ROOT"] = runtimeRoot.absolutePath
                env["XDG_RUNTIME_DIR"] = File(runtimeRoot, "tmp").apply { mkdirs() }.absolutePath
                env["SSL_CERT_FILE"] = File(runtimeRoot, "etc/ssl/certs/ca-certificates.crt").absolutePath
                val runtimeBinPath = File(runtimeRoot, "bin").absolutePath
                env["PATH"] = "$runtimeBinPath:${System.getenv("PATH") ?: "/system/bin"}"
                // Bachata S4 GPU async staging sync + FEXCore JIT optimizations
                env["BACHATA_STAGING_STRICT_BUFFER_CACHE"] = "1"
                env["BACHATA_STAGING_STRICT_SCRATCH"] = "1"
                env["BACHATA_STAGING_STRICT_STREAM"] = "1"
                env["BACHATA_STAGING_FHD_RING"] = "1"
                env["BACHATA_JIT_CACHE"] = "1"
                env["BACHATA_JIT_WARMUP"] = "1"
                env["FEX_MULTIBLOCK"] = "1"
                env["FEX_TSOENABLED"] = "1"
                env["FEX_HALFBARRIERTSOENABLED"] = "1"
                env["FEX_VECTORTSOENABLED"] = "0"
                env["FEX_DYNAMICL1CACHE"] = "1"
                env["FEX_MAXINST"] = "5000"
                env["MESA_SHADER_CACHE_DIR"] = File(runtimeRoot, ".cache/mesa_shader_cache").apply { mkdirs() }.absolutePath
                env["MESA_SHADER_CACHE_MAX_SIZE"] = "2G"
                onLog("[PGPS4-OPT] Bachata GPU Staging Sync + FEX JIT Cache enabled")
                val gameCfg = GameConfigManager.loadConfig(context, game.titleId)
                GameConfigManager.applyConfigToShadPs4(context, runtimeRoot, game.titleId)
                env["DISPLAY"] = x11Display
                env["SDL_VIDEODRIVER"] = "x11"
                env["XDG_SESSION_TYPE"] = "x11"
                env["BACHATA_VORTEK_SOCKET"] = socketFile.absolutePath
                env["BACHATA_VORTEK_LOG_LEVEL"] = "1"
                env["BACHATA_VORTEK_HANDSHAKE"] = "1"
                if (resolvedPatch != null) {
                    env["GGPS4_PATCH_DIR"] = resolvedPatch.patchDir.absolutePath
                    val patchSceMod = File(resolvedPatch.patchDir, "sce_module")
                    if (patchSceMod.isDirectory) {
                        val patchPrxs = patchSceMod.listFiles { f -> f.isFile && f.name.endsWith(".prx", ignoreCase = true) } ?: emptyArray()
                        for (prx in patchPrxs) {
                            for (dstDir in sysModTargets) {
                                try {
                                    dstDir.mkdirs()
                                    prx.copyTo(File(dstDir, prx.name), overwrite = true)
                                } catch (_: Exception) {}
                            }
                        }
                        if (patchPrxs.isNotEmpty()) {
                            onLog("[GGPS4-PATCH] Overlaid ${patchPrxs.size} patch sce_module PRX files")
                        }
                    }
                }
                if (vortekIcd.exists()) {
                    env["VK_ICD_FILENAMES"] = vortekIcd.absolutePath
                    env["VK_DRIVER_FILES"] = vortekIcd.absolutePath
                }
                val audioSock = File(context.filesDir, "bachata_audio.sock")
                val aServer = BachataAudioServer(audioSock)
                aServer.start(onLog)
                audioServer = aServer
                env["BACHATA_ALSA_SOCKET"] = audioSock.absolutePath
                val bachataDevDir = File(runtimeRoot, "bachata_dev").apply { mkdirs() }
                File(bachataDevDir, "x11_fd_present_off").writeText("1")
                env["BACHATA_DEV_DIR"] = bachataDevDir.absolutePath
                onLog("[GGPS4] Enabled BACHATA_DEV_DIR/x11_fd_present_off (using Vortek Swapchain)")
                if (false) {
                }

                pb.redirectErrorStream(true)
                val proc = pb.start()
                activeProcess = proc

                // Live-tail shad_log.txt while shadps4-arm64-fex runs
                val logWatchTargets = listOf(
                    File(runtimeRoot, "bin/user/log/shad_log.txt"),
                    File(runtimeRoot, "user/log/shad_log.txt"),
                    File(runtimeRoot, ".local/share/shadPS4/log/shad_log.txt")
                )
                logWatchTargets.forEach { if (it.exists()) it.delete() }

                shadLogTailerAlive = true
                val shadLogTailer = Thread {
                    var activeFile: File? = null
                    var offset = 0L
                    while (shadLogTailerAlive) {
                        try {
                            if (activeFile == null || !activeFile!!.exists()) {
                                activeFile = logWatchTargets.firstOrNull { it.exists() && it.length() > 0L }
                            }
                            val f = activeFile
                            if (f != null && f.exists()) {
                                val len = f.length()
                                if (len < offset) offset = 0L
                                if (len > offset) {
                                    java.io.RandomAccessFile(f, "r").use { raf ->
                                        raf.seek(offset)
                                        val chunk = ByteArray((len - offset).toInt().coerceAtMost(32768))
                                        val read = raf.read(chunk)
                                        if (read > 0) {
                                            offset += read
                                            String(chunk, 0, read, Charsets.UTF_8)
                                                .lines()
                                                .filter { it.isNotBlank() }
                                                .forEach { onLog("[shadPS4] $it") }
                                        }
                                    }
                                }
                            }
                            Thread.sleep(300)
                        } catch (_: InterruptedException) {
                            break
                        } catch (_: Exception) {}
                    }
                }.apply { isDaemon = true; start() }

                proc.inputStream.bufferedReader().use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        onLog(line)
                        line = reader.readLine()
                    }
                }
                val code = proc.waitFor()
                shadLogTailerAlive = false
                shadLogTailer.interrupt()
                val logCandidates = listOf(
                    File(runtimeRoot, "bin/user/log/shad_log.txt"),
                    File(runtimeRoot, "user/log/shad_log.txt"),
                    File(runtimeRoot, ".local/share/shadPS4/log/shad_log.txt")
                )
                val shadLog = logCandidates.firstOrNull { it.exists() }
                if (shadLog != null) {
                    shadLog.readLines().takeLast(120).forEach { onLog("[shadPS4] $it") }
                }
                onLog("[GGPS4] Process exited with code $code")
                onExit(code)
            } catch (e: Exception) {
                onLog("[FATAL] ${e.message}")
                onExit(-3)
            }
        }.start()
    }

    private fun killOrphanEmulatorProcesses() {
        val myUid = android.os.Process.myUid()
        val myPid = android.os.Process.myPid()
        try {
            val procDir = File("/proc")
            procDir.listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == myPid) return@forEach
                try {
                    val cmdline = File(dir, "cmdline").readText()
                    if (cmdline.contains("shadps4", ignoreCase = true) ||
                        cmdline.contains("box64", ignoreCase = true)) {
                        val status = File(dir, "status").readText()
                        val uidLine = status.lineSequence().firstOrNull { it.startsWith("Uid:") }
                        val procUid = uidLine?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
                        if (procUid == myUid) {
                            android.os.Process.sendSignal(pid, 9)
                        }
                    }
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    fun stopGame() {
        try { activeProcess?.destroyForcibly() } catch (_: Exception) {}
        activeProcess = null
        killOrphanEmulatorProcesses()
        try { audioServer?.stop() } catch (_: Exception) {}
        audioServer = null
        try { vortekServer?.stop() } catch (_: Exception) {}
        try { embeddedX11?.stop() } catch (_: Exception) {}
        embeddedX11 = null
        vortekServer = null
    }

    fun ensureStoragePermission(activity: android.app.Activity) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            if (!android.os.Environment.isExternalStorageManager()) {
                try {
                    val intent = android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:${activity.packageName}")
                    )
                    activity.startActivity(intent)
                } catch (_: Exception) {
                }
            }
        } else {
            val perms = arrayOf(
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
            if (perms.any { androidx.core.content.ContextCompat.checkSelfPermission(activity, it) != android.content.pm.PackageManager.PERMISSION_GRANTED }) {
                androidx.core.app.ActivityCompat.requestPermissions(activity, perms, 1001)
            }
        }
    }
}
