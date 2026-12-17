package com.ggtech.pgps4

import org.json.JSONObject

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

data class GameConfig(
    val runtimeMode: String = "GLIBC",
    val audioBackend: String = "SDL",
    val isDevKit: Boolean = false,
    val copyGPUBuffers: Boolean = false,
    val readbacks: Boolean = false,
    val nullGpu: Boolean = false,
    val logType: String = "async",
    val vblankDivider: Int = 1,
    val resLabel: String = "720p",
    val box64BigBlock: Int = 0,
    val box64StrongMem: Int = 2,
    val box64SafeFlags: Int = 2,
    val box64Forward: Int = 128,
    val patch60Fps: Boolean = true,
    val patchSkipIntro: Boolean = false,
    val patchNoMotionBlur: Boolean = false,
    val fpsLimit: Int = 0,
    val presentMode: String = "Auto",
    val displayMode: String = "Fit",
    val pipelineCache: Boolean = true,
    val fsRelaxedPrecision: Boolean = true,
    val fsrEnabled: Boolean = false,
    val rcasEnabled: Boolean = false,
    val directMemoryAccess: Boolean = false,
    val isNeoMode: Boolean = false,
    val bigCoreAffinity: Boolean = false,
    val fexTso: Boolean = true,
    val fexMultiblock: Boolean = true,
    val fexX87Reduced: Boolean = true,
    val fexMaxInst: Int = 0,
    val internalScreenWidth: Int = 1280,
    val internalScreenHeight: Int = 720,
    val windowWidth: Int = 1280,
    val windowHeight: Int = 720,
    val fullScreen: Boolean = false,
    val fullScreenMode: String = "Windowed",
    val readbacksMode: Int = 0,
    val readbackLinearImages: Boolean = false,
    val rcasAttenuation: Int = 250,
    val hdrAllowed: Boolean = false,
    val dumpShaders: Boolean = false,
    val patchShaders: Boolean = false
)

data class TurnipDriverEntry(
    val id: String,
    val displayName: String,
    val soFile: File
)

object GameConfigManager {
    private const val PREFS_NAME = "ggps4_game_configs"

    fun loadConfig(context: Context, titleId: String): GameConfig {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val k = if (titleId.isBlank()) "global" else titleId
        fun str(n: String, d: String) = if (p.contains("${k}_$n")) (p.getString("${k}_$n", d) ?: d) else (p.getString("global_$n", d) ?: d)
        fun bool(n: String, d: Boolean) = if (p.contains("${k}_$n")) p.getBoolean("${k}_$n", d) else p.getBoolean("global_$n", d)
        fun int(n: String, d: Int) = if (p.contains("${k}_$n")) p.getInt("${k}_$n", d) else p.getInt("global_$n", d)
        // One global resolution. Old title-specific dimensions are ignored.
        val preset = RuntimeEngine.getSavedResolution(context)
        val rbLegacy = bool("readbacks", false)
        val rbMode = int("readbacksMode", if (rbLegacy) 1 else 0).coerceIn(0, 2)
        val intW = preset.width
        val intH = preset.height
        val winW = p.getInt("global_windowWidth", intW).coerceIn(320, 3840)
        val winH = p.getInt("global_windowHeight", intH).coerceIn(180, 2160)
        val base = GameConfig(
            runtimeMode = "BIONIC",
            audioBackend = str("audioBackend", "SDL"),
            isDevKit = bool("isDevKit", false),
            copyGPUBuffers = bool("copyGPUBuffers", false),
            readbacks = rbMode > 0,
            nullGpu = bool("nullGpu", false),
            logType = str("logType", "async"),
            vblankDivider = 1,
            resLabel = preset.label,
            fpsLimit = globalFpsTarget(context),
            presentMode = str("presentMode", "Auto"),
            displayMode = str("displayMode", "Fit"),
            pipelineCache = bool("pipelineCache", true),
            fsRelaxedPrecision = bool("fsRelaxedPrecision", true),
            fsrEnabled = bool("fsrEnabled", false),
            rcasEnabled = bool("rcasEnabled", false),
            directMemoryAccess = bool("directMemoryAccess", false),
            isNeoMode = bool("isNeoMode", false),
            bigCoreAffinity = bool("bigCoreAffinity", false),
            fexTso = bool("fexTso", true),
            fexMultiblock = bool("fexMultiblock", true),
            fexX87Reduced = bool("fexX87Reduced", true),
            fexMaxInst = int("fexMaxInst", 0),
            internalScreenWidth = intW,
            internalScreenHeight = intH,
            windowWidth = winW,
            windowHeight = winH,
            fullScreen = bool("fullScreen", false),
            fullScreenMode = str("fullScreenMode", "Windowed"),
            readbacksMode = rbMode,
            readbackLinearImages = bool("readbackLinearImages", rbLegacy),
            rcasAttenuation = int("rcasAttenuation", 250).coerceIn(0, 1000),
            hdrAllowed = bool("hdrAllowed", false),
            dumpShaders = bool("dumpShaders", false),
            patchShaders = bool("patchShaders", false)
        )
        // Never persist these overrides into the user's global profile.
        val cb = captainMode(context, titleId)
        if (cb in listOf("A", "B", "C", "D")) return base.copy(
            readbacks = cb in listOf("A", "B"), readbacksMode = if (cb in listOf("A", "B")) 2 else 0, readbackLinearImages = false,
            copyGPUBuffers = cb == "A" || cb == "D", directMemoryAccess = false,
            presentMode = "Fifo", fexTso = true, fexMultiblock = false,
            fexMaxInst = 2000, fpsLimit = 0, logType = "async"
        )
        return if (useTitleCompat(context, titleId)) base.copy(
            readbacks = true, readbacksMode = 2, copyGPUBuffers = true,
            directMemoryAccess = false, presentMode = "Fifo", fexTso = true,
            fexMultiblock = false, fexMaxInst = 2000, fpsLimit = 0
        ) else base
    }

    // Match SFO metadata, never guess from a shared eboot.bin filename.
    @Volatile private var captainKey: String? = null
    fun identifyGame(bin: Ps4BinaryInfo) {
        val name = bin.sfoTitle.orEmpty().lowercase(java.util.Locale.ROOT)
            .filter { it.isLetterOrDigit() }
        captainKey = if (name == "captainblood" || bin.sfoTitleId?.trim().equals("CUSA50160", true)) GameBootManager.titleKey(bin) else null
    }
    fun captainChoice(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("cb_test_v1", "B") ?: "B"
    fun setCaptainChoice(context: Context, value: String) {
        require(value in listOf("A", "B", "C", "D", "Off"))
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("cb_test_v1", value).apply()
    }
    fun captainMode(context: Context, titleId: String): String =
        if (titleId != "global" && titleId == captainKey) captainChoice(context) else "Off"

    fun useTitleCompat(context: Context, titleId: String): Boolean =
        captainMode(context, titleId) != "Off" ||
        titleId.isNotBlank() && titleId != "global" &&
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean("compat_title_$titleId", false)

    fun setTitleCompat(context: Context, titleId: String, enabled: Boolean) {
        if (titleId.isBlank() || titleId == "global") return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean("compat_title_$titleId", enabled).apply()
    }

    fun saveConfig(context: Context, titleId: String, cfg: GameConfig, saveDisplay: Boolean = false) {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val k = if (titleId.isBlank()) "global" else titleId
        val intW = cfg.internalScreenWidth.coerceIn(320, 3840)
        val intH = cfg.internalScreenHeight.coerceIn(180, 2160)
        val winW = cfg.windowWidth.coerceIn(320, 3840)
        val winH = cfg.windowHeight.coerceIn(180, 2160)
        val rbMode = cfg.readbacksMode.coerceIn(0, 2)
        val matched = RuntimeEngine.resolutionOptions.find { it.width == intW && it.height == intH }
        val cleanLabel = matched?.label ?: "${intW}x${intH}"
        p.edit()
            .putString("${k}_audioBackend", cfg.audioBackend)
            .putBoolean("${k}_isDevKit", cfg.isDevKit)
            .putBoolean("${k}_copyGPUBuffers", cfg.copyGPUBuffers)
            .putBoolean("${k}_readbacks", rbMode > 0)
            .putInt("${k}_readbacksMode", rbMode)
            .putBoolean("${k}_readbackLinearImages", cfg.readbackLinearImages)
            .putBoolean("${k}_nullGpu", cfg.nullGpu)
            .putString("${k}_logType", cfg.logType)
            .apply {
                if (saveDisplay && k == "global") {
                    putString("global_resLabel", cleanLabel)
                    putInt("global_internalScreenWidth", intW)
                    putInt("global_internalScreenHeight", intH)
                    putInt("global_windowWidth", winW)
                    putInt("global_windowHeight", winH)
                }
            }
            .putString("${k}_presentMode", cfg.presentMode)
            .putString("${k}_displayMode", cfg.displayMode)
            .putBoolean("${k}_pipelineCache", cfg.pipelineCache)
            .putBoolean("${k}_fsRelaxedPrecision", cfg.fsRelaxedPrecision)
            .putBoolean("${k}_fsrEnabled", cfg.fsrEnabled)
            .putBoolean("${k}_rcasEnabled", cfg.rcasEnabled)
            .putInt("${k}_rcasAttenuation", cfg.rcasAttenuation.coerceIn(0, 1000))
            .putBoolean("${k}_directMemoryAccess", cfg.directMemoryAccess)
            .putBoolean("${k}_isNeoMode", cfg.isNeoMode)
            .putBoolean("${k}_bigCoreAffinity", cfg.bigCoreAffinity)
            .putBoolean("${k}_fexTso", cfg.fexTso)
            .putBoolean("${k}_fexMultiblock", cfg.fexMultiblock)
            .putBoolean("${k}_fexX87Reduced", cfg.fexX87Reduced)
            .putInt("${k}_fexMaxInst", cfg.fexMaxInst)
            .putBoolean("${k}_fullScreen", cfg.fullScreen)
            .putString("${k}_fullScreenMode", cfg.fullScreenMode)
            .putBoolean("${k}_hdrAllowed", cfg.hdrAllowed)
            .putBoolean("${k}_dumpShaders", cfg.dumpShaders)
            .putBoolean("${k}_patchShaders", cfg.patchShaders)
            .apply()
        // SharedPreferences is updated immediately. Write runtime files once at launch.
    }

    fun getResolutionBadge(context: Context): String {
        val c = loadConfig(context, "global")
        val preset = RuntimeEngine.resolutionOptions.find { it.width == c.internalScreenWidth && it.height == c.internalScreenHeight }
        return preset?.label ?: "${c.internalScreenWidth}x${c.internalScreenHeight}"
    }

    fun getActiveConfigSummary(context: Context, titleId: String = "global"): String {
        val c = loadConfig(context, titleId)
        val freq = getEffectiveVblankFrequency(context, titleId)
        val pm = resolvePresentMode(c.presentMode, getThermalProfile(context), freq)
        return "[PGPS4-CFG] user/config.json -> Internal=${c.internalScreenWidth}x${c.internalScreenHeight} Window=${c.windowWidth}x${c.windowHeight} VBlank=${freq}Hz Present=$pm Display=${c.displayMode} Cache=${c.pipelineCache} FP16=${c.fsRelaxedPrecision} FSR=${c.fsrEnabled} RCAS=${c.rcasEnabled}(${c.rcasAttenuation}) RB=${c.readbacksMode} LinearRB=${c.readbackLinearImages} CopyBuf=${c.copyGPUBuffers} DMA=${c.directMemoryAccess} Neo=${c.isNeoMode} DevKit=${c.isDevKit} Audio=${c.audioBackend}"
    }

    fun resolvePresentMode(presentMode: String, thermalProfile: String, vblankFreq: Int): String = when (presentMode) {
        "Fifo", "Mailbox", "Immediate", "FifoRelaxed" -> presentMode
        else -> if (thermalProfile == "turbo" && vblankFreq > 45) "Mailbox" else "Fifo"
    }


    fun isFpsOverlayEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean("show_fps_overlay", true)
    }

    fun setFpsOverlayEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean("show_fps_overlay", enabled).apply()
    }

    fun isMainSystemLogEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean("enable_main_system_log", false)
    }

    fun setMainSystemLogEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean("enable_main_system_log", enabled).apply()
        GameBootManager.setMainSystemLogEnabled(enabled)
    }

    fun isGpuDriverLogEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean("enable_gpu_driver_log", false)
    }

    fun setGpuDriverLogEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean("enable_gpu_driver_log", enabled).apply()
        GameBootManager.setGpuDriverLogEnabled(enabled)
    }

    fun getThermalProfile(context: Context): String {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("thermal_profile", "balanced") ?: "balanced"
        return when (raw) {
            "compat", "cool", "balanced", "turbo" -> raw
            else -> "balanced"
        }
    }

    fun setThermalProfile(context: Context, profile: String) {
        val clean = when (profile) {
            "compat", "cool", "balanced", "turbo" -> profile
            else -> "balanced"
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("thermal_profile", clean).apply()
    }

    fun globalFpsTarget(context: Context): Int =
        if (getThermalProfile(context) == "cool") 30 else 0

    fun getEffectiveFrameGenMode(context: Context, titleId: String): String {
        if (useTitleCompat(context, titleId)) return "off"
        if (getThermalProfile(context) in listOf("cool", "compat")) return "off"
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val k = if (titleId.isBlank()) "global" else titleId
        val raw = p.getString("${k}_zfgMode", null) ?: p.getString("global_zfgMode", "off") ?: "off"
        return when (raw) {
            "2x", "2x_hq" -> raw
            else -> "off"
        }
    }

    fun setFrameGenMode(context: Context, titleId: String, mode: String) {
        val clean = when (mode) {
            "2x", "2x_hq" -> mode
            else -> "off"
        }
        val k = if (titleId.isBlank()) "global" else titleId
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("${k}_zfgMode", clean)
            .putString("global_zfgMode", clean)
            .apply()
    }

    fun frameGenLabel(mode: String): String = when (mode) {
        "2x" -> "2x Fast"
        "2x_hq" -> "2x HQ"
        else -> "OFF"
    }

    fun getEffectiveVblankFrequency(context: Context, titleId: String = "global"): Int {
        if (useTitleCompat(context, titleId)) return 60
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (getThermalProfile(context) == "compat") return 60
        return p.getInt("global_vblankFreq", 60).coerceIn(10, 240)
    }

    fun setVblankFrequency(context: Context, titleId: String = "global", freq: Int): Int {
        if (getThermalProfile(context) == "compat") return 60
        val clean = freq.coerceIn(10, 240)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt("global_vblankFreq", clean).putInt("global_fpsLimit", 0).apply()
        return clean
    }

    // Only emulator settings belong here. Do not traverse saves, caches or game data.
    private val configDirs = listOf("user", ".local/share/shadPS4", ".config/shadPS4", "")

    @Synchronized
    private fun syncAllConfigJsons(context: Context, root: File, titleId: String) {
        val cfg = loadConfig(context, titleId)
        val freq = getEffectiveVblankFrequency(context, titleId)
        val thermal = getThermalProfile(context)
        val present = resolvePresentMode(cfg.presentMode, thermal, freq)
        val dispMode = if (cfg.displayMode in listOf("Fit", "Stretch", "Crop")) cfg.displayMode else "Fit"
        val mainLog = isMainSystemLogEnabled(context)
        val gpuLog = isGpuDriverLogEnabled(context)
        val anyLog = mainLog || gpuLog || captainMode(context, titleId) != "Off"
        val isSyncLog = cfg.logType.equals("sync", true)
        val audioOrd = if (cfg.audioBackend.equals("OpenAL", true)) 1 else 0

        val targets = configDirs.map { dir -> File(File(root, dir), "config.json") }
            .filterIndexed { i, file -> i < 2 || file.isFile }
        for (f in targets) try {
            f.parentFile?.mkdirs()
            val raw = if (f.exists()) f.readText().trim() else ""
            if (raw.isNotEmpty() && !raw.startsWith("{")) {
                android.util.Log.w("PGPS4-Config", "Skipped unexpected format: $f")
                continue
            }
            val rootObj = if (raw.isEmpty()) JSONObject() else JSONObject(raw)

            val gpu = rootObj.optJSONObject("GPU") ?: JSONObject()
            gpu.put("vblank_frequency", freq)
            gpu.put("internal_screen_width", cfg.internalScreenWidth.coerceIn(320, 3840))
            gpu.put("internal_screen_height", cfg.internalScreenHeight.coerceIn(180, 2160))
            gpu.put("window_width", cfg.windowWidth.coerceIn(320, 3840))
            gpu.put("window_height", cfg.windowHeight.coerceIn(180, 2160))
            gpu.put("full_screen", cfg.fullScreen)
            gpu.put("full_screen_mode", if (cfg.fullScreenMode in listOf("Windowed", "Fullscreen", "Borderless")) cfg.fullScreenMode else "Windowed")
            gpu.put("present_mode", present)
            gpu.put("display_mode", dispMode)
            gpu.put("copy_gpu_buffers", cfg.copyGPUBuffers)
            gpu.put("readbacks_mode", cfg.readbacksMode.coerceIn(0, 2))
            gpu.put("readback_linear_images_enabled", cfg.readbackLinearImages)
            gpu.put("direct_memory_access_enabled", cfg.directMemoryAccess)
            gpu.put("null_gpu", cfg.nullGpu)
            gpu.put("fs_relaxed_precision", cfg.fsRelaxedPrecision)
            gpu.put("fsr_enabled", cfg.fsrEnabled)
            gpu.put("rcas_enabled", cfg.rcasEnabled)
            gpu.put("rcas_attenuation", cfg.rcasAttenuation.coerceIn(0, 1000))
            gpu.put("hdr_allowed", cfg.hdrAllowed)
            gpu.put("dump_shaders", cfg.dumpShaders)
            gpu.put("patch_shaders", cfg.patchShaders)
            rootObj.put("GPU", gpu)

            val vk = rootObj.optJSONObject("Vulkan") ?: JSONObject()
            vk.put("pipeline_cache_enabled", cfg.pipelineCache)
            vk.put("pipeline_cache_archived", cfg.pipelineCache)
            vk.put("vkvalidation_core_enabled", false)
            vk.put("vkvalidation_enabled", false)
            rootObj.put("Vulkan", vk)

            val audio = rootObj.optJSONObject("Audio") ?: JSONObject()
            audio.put("audio_backend", audioOrd)
            rootObj.put("Audio", audio)

            val gen = rootObj.optJSONObject("General") ?: JSONObject()
            gen.put("dev_kit_mode", cfg.isDevKit)
            gen.put("neo_mode", cfg.isNeoMode)
            gen.put("big_core_affinity", cfg.bigCoreAffinity)
            rootObj.put("General", gen)

            val log = rootObj.optJSONObject("Log") ?: JSONObject()
            log.put("enable", anyLog)
            log.put("sync", isSyncLog)
            log.put("type", if (isSyncLog) "sync" else "async")
            log.put("skip_duplicate", true)
            rootObj.put("Log", log)

            val updated = rootObj.toString(2)
            if (raw != updated) writeConfig(f, updated)
        } catch (e: Exception) {
            android.util.Log.w("PGPS4-Config", "Cannot update $f", e)
        }
    }

    private fun collectConfigTomls(root: File): List<File> =
        configDirs.map { File(File(root, it), "config.toml") }.filter { it.isFile }

    fun frameGenTargetHz(vblankFreq: Int, fgMode: String): Int {
        val base = vblankFreq.coerceIn(10, 240)
        return if (fgMode == "off") {
            base.coerceIn(24, 120)
        } else {
            (base * 2).coerceIn(60, 120)
        }
    }

    fun applyAutoConfig(context: Context, titleId: String): GameConfig {
        val preset = if (titleId.equals("CUSA01715", ignoreCase = true) || titleId.contains("01715")) {
            GameConfig(
                runtimeMode = "GLIBC",
                audioBackend = "SDL",
                isDevKit = false,
                copyGPUBuffers = false,
                readbacks = false,
                nullGpu = false,
                logType = "async",
                vblankDivider = 1,
                resLabel = "720p",
                box64BigBlock = 0,
                box64StrongMem = 2,
                box64SafeFlags = 2,
                box64Forward = 128,
                patch60Fps = true,
                patchSkipIntro = false,
                patchNoMotionBlur = true
            )
        } else {
            GameConfig(
                runtimeMode = "GLIBC",
                audioBackend = "SDL",
                isDevKit = false,
                copyGPUBuffers = false,
                readbacks = false,
                nullGpu = false,
                logType = "async",
                vblankDivider = 1,
                resLabel = "720p",
                box64BigBlock = 0,
                box64StrongMem = 2,
                box64SafeFlags = 2,
                box64Forward = 128
            )
        }
        val current = loadConfig(context, titleId)
        val merged = preset.copy(resLabel = current.resLabel,
            internalScreenWidth = current.internalScreenWidth, internalScreenHeight = current.internalScreenHeight,
            windowWidth = current.windowWidth, windowHeight = current.windowHeight)
        saveConfig(context, titleId, merged)
        return merged
    }

    fun applyConfigToShadPs4(context: Context, runtimeRoot: File, titleId: String) {
        try {
            XmlPatchManager.syncToRuntime(context, runtimeRoot)
        } catch (e: Exception) {
            android.util.Log.w("PGPS4-Config", "Patch sync failed, applying display settings", e)
        }
        val cfg = loadConfig(context, titleId)

        syncAllConfigJsons(context, runtimeRoot, titleId)
        val targets = collectConfigTomls(runtimeRoot)
        for (file in targets) {
            try {
                if (!file.exists()) continue
                val original = file.readText()
                var txt = original
                txt = replaceToml(txt, "screenWidth", cfg.internalScreenWidth.toString())
                txt = replaceToml(txt, "screenHeight", cfg.internalScreenHeight.toString())
                val targetVblankFreq = getEffectiveVblankFrequency(context, titleId)
                txt = replaceToml(txt, "vblankDivider", "1")
                txt = upsertTomlInSection(txt, "GPU", "vblankFrequency", targetVblankFreq.toString())
                txt = upsertTomlInSection(txt, "GPU", "vblank_frequency", targetVblankFreq.toString())
                txt = replaceToml(txt, "isDevKit", cfg.isDevKit.toString())
                txt = replaceToml(txt, "directMemoryAccess", cfg.directMemoryAccess.toString())
                txt = replaceToml(txt, "copyGPUBuffers", cfg.copyGPUBuffers.toString())
                txt = replaceToml(txt, "shouldCopyGPUBuffers", cfg.copyGPUBuffers.toString())
                val rbMode = cfg.readbacksMode.coerceIn(0, 2).toString()
                txt = replaceToml(txt, "readbacks", cfg.readbacks.toString())
                txt = replaceToml(txt, "readbackLinearImages", cfg.readbackLinearImages.toString())
                txt = replaceToml(txt, "readbacksMode", rbMode)
                txt = replaceToml(txt, "readbacks_mode", rbMode)
                txt = replaceToml(txt, "pipelineCacheEnable", cfg.pipelineCache.toString())
                txt = replaceToml(txt, "pipeline_cache_enabled", cfg.pipelineCache.toString())
                txt = replaceToml(txt, "pipelineCacheArchive", "false")
                txt = replaceToml(txt, "pipeline_cache_archived", "false")
                val thermalProfile = getThermalProfile(context)
                val targetPresentMode = "\"${resolvePresentMode(cfg.presentMode, thermalProfile, targetVblankFreq)}\""
                txt = replaceToml(txt, "presentMode", targetPresentMode)
                txt = replaceToml(txt, "present_mode", targetPresentMode)
                txt = replaceToml(txt, "nullGpu", cfg.nullGpu.toString())
                // Silence native C++ logging completely when both log toggles are OFF (0% pipe-stall overhead)
                val mainLogOn = isMainSystemLogEnabled(context)
                val gpuLogOn = isGpuDriverLogEnabled(context)
                val targetLogFilter = when {
                    captainMode(context, titleId) != "Off" -> "\"*:Warning Config:Info Render.Vulkan:Info\""
                    mainLogOn -> "\"*:Warning Loader:Info Render.Vulkan:Info\""
                    gpuLogOn -> "\"*:Critical Render.Vulkan:Info Render:Warning\""
                    else -> "\"*:Critical\""
                }
                txt = replaceToml(txt, "logType", "\"async\"")
                txt = replaceToml(txt, "logFilter", targetLogFilter)
                txt = replaceToml(txt, "log_filter", targetLogFilter)
                txt = replaceToml(txt, "audio_backend", "\"${cfg.audioBackend}\"")
                if (txt != original) writeConfig(file, txt)
            } catch (e: Exception) {
                android.util.Log.w("PGPS4-Config", "Cannot write $file", e)
            }
        }
    }

    @Synchronized
    private fun writeConfig(file: File, text: String) {
        val atomic = android.util.AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(text.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
    }

    private fun replaceToml(content: String, key: String, value: String): String {
        val regex = Regex("""(?m)^(\s*)$key\s*=\s*.*$""")
        return if (regex.containsMatchIn(content)) {
            regex.replace(content, "$1$key = $value")
        } else {
            content
        }
    }

    private fun upsertTomlInSection(content: String, section: String, key: String, value: String): String {
        val keyRegex = Regex("""(?m)^(\s*)$key\s*=\s*.*$""")
        if (keyRegex.containsMatchIn(content)) {
            return keyRegex.replace(content) { m -> "${m.groupValues[1]}$key = $value" }
        }
        val secRegex = Regex("""(?m)^\[$section\]\s*$""")
        return if (secRegex.containsMatchIn(content)) {
            secRegex.replace(content) { m -> "${m.value.trimEnd()}\n$key = $value" }
        } else {
            content.trimEnd() + "\n\n[$section]\n$key = $value\n"
        }
    }

    private fun getTurnipPoolDir(context: Context): File =
        File(RuntimeEngine.getRuntimeDir(context), "turnip_pool").apply { mkdirs() }

    private fun ensureBundledDriversExtracted(context: Context, pool: File) {
        try {
            val driverZips = context.assets.list("drivers")?.filter { it.endsWith(".zip") } ?: return
            for (zipName in driverZips) {
                val cleanName = zipName.removeSuffix(".zip")
                val dir = File(pool, "bundled_$cleanName")
                val hasSo = dir.listFiles()?.any { it.name.endsWith(".so") && it.length() > 1024 } == true
                if (hasSo) continue
                dir.mkdirs()
                context.assets.open("drivers/$zipName").use { raw ->
                    ZipInputStream(BufferedInputStream(raw)).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            if (!entry.isDirectory && (entry.name.endsWith(".so") || entry.name.endsWith(".json"))) {
                                val out = File(dir, File(entry.name).name)
                                FileOutputStream(out).use { fos -> zis.copyTo(fos, 65536) }
                                if (entry.name.endsWith(".so")) out.setExecutable(true, false)
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }
                File(dir, "name.txt").writeText(cleanName)
            }
        } catch (_: Exception) {}
    }

    fun listTurnipDrivers(context: Context): List<TurnipDriverEntry> {
        val list = mutableListOf<TurnipDriverEntry>()
        val pool = getTurnipPoolDir(context)
        ensureBundledDriversExtracted(context, pool)
        pool.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() }?.forEach { dir ->
            val so = dir.listFiles()?.firstOrNull { it.name.endsWith(".so") && it.length() > 1024 }
            if (so != null) {
                val labelFile = File(dir, "name.txt")
                val label = if (labelFile.exists()) labelFile.readText().trim() else dir.name
                list.add(TurnipDriverEntry(dir.name, label, so))
            }
        }
        val legacyDir = File(RuntimeEngine.getRuntimeDir(context), "turnip")
        val legacySo = legacyDir.listFiles()?.firstOrNull { it.name.endsWith(".so") && it.length() > 1024 }
        if (legacySo != null && list.none { it.soFile.name == legacySo.name && it.soFile.length() == legacySo.length() }) {
            list.add(TurnipDriverEntry("legacy_turnip", "Turnip (${legacySo.name})", legacySo))
        }
        return list
    }

    fun getActiveTurnipId(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("active_turnip_id", "") ?: ""
    }

    fun setActiveTurnipDriver(context: Context, entry: TurnipDriverEntry) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("active_turnip_id", entry.id).apply()
        RuntimeEngine.setDriverMode(context, "turnip")
    }

    fun getActiveTurnipFile(context: Context): File? {
        val drivers = listTurnipDrivers(context)
        if (drivers.isEmpty()) return null
        val activeId = getActiveTurnipId(context)
        return (drivers.find { it.id == activeId } ?: drivers.first()).soFile
    }

    fun importTurnipZipToPool(context: Context, input: InputStream, rawName: String): Result<TurnipDriverEntry> = runCatching {
        val cleanName = rawName.removeSuffix(".zip").ifBlank { "Turnip_${System.currentTimeMillis()}" }
        val id = "drv_${System.currentTimeMillis()}"
        val dir = File(getTurnipPoolDir(context), id).apply { mkdirs() }
        var extracted: File? = null
        ZipInputStream(BufferedInputStream(input)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.endsWith(".so")) {
                    val out = File(dir, File(entry.name).name)
                    FileOutputStream(out).use { fos -> zis.copyTo(fos) }
                    out.setExecutable(true, false)
                    extracted = out
                    break
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        val soFile = extracted ?: run {
            dir.deleteRecursively()
            throw IllegalStateException("No .so Vulkan driver found in ZIP")
        }
        File(dir, "name.txt").writeText(cleanName)
        TurnipDriverEntry(id, cleanName, soFile)
    }

    fun getVulkanLoadMechanism(context: Context): String {
        return context.getSharedPreferences("pgps4_vk_loader", Context.MODE_PRIVATE)
            .getString("load_mechanism", "adrenotools") ?: "adrenotools"
    }

    fun setVulkanLoadMechanism(context: Context, mode: String) {
        val clean = if (mode == "direct-icd") "direct-icd" else "adrenotools"
        context.getSharedPreferences("pgps4_vk_loader", Context.MODE_PRIVATE)
            .edit().putString("load_mechanism", clean).apply()
    }

    fun sha256Hex(file: File): String {
        return try {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            java.io.FileInputStream(file).use { fis ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            ""
        }
    }

}
