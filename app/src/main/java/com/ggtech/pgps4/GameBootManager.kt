package com.ggtech.pgps4

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.view.Surface
import org.bachatas4.xserver.xserver.XKeycode
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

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
    private var appContext: Context? = null
    @Volatile var runtimeExitCode: Int? = null
        private set

    @Volatile
    private var activeSurface: Surface? = null

    @Volatile
    private var fexOutputNote: String = "FEX + Vortek Bridge: Ready"

    @Volatile
    private var lastPressedButtons: Set<String> = emptySet()

    private val logLock = Any()
    private val mainSystemLogs = java.util.ArrayDeque<String>(640)
    private val gpuDriverLogs = java.util.ArrayDeque<String>(320)
    private val gpuLogVersion = java.util.concurrent.atomic.AtomicLong(1L)
    private val ansiEscapeRegex = Regex("\u001B\\[[;\\d]*[A-Za-z]")
    @Volatile private var mainSystemLogEnabled: Boolean = false
    @Volatile private var gpuDriverLogEnabled: Boolean = false
    @Volatile private var sessionLogOut: java.io.BufferedOutputStream? = null
    @Volatile private var sessionLogOpenAttempted: Boolean = false
    private var lastFlushMs = 0L
    private var lastGpuLineRaw: String = ""
    private var lastGpuRepeatCount: Int = 1

    private fun openSessionLogFileLocked(truncate: Boolean) {
        try { sessionLogOut?.close() } catch (_: Throwable) {}
        sessionLogOut = null
        sessionLogOpenAttempted = true
        if (!mainSystemLogEnabled) return
        sessionLogOut = try {
            val dir = java.io.File("/storage/emulated/0/PGPS4")
            dir.mkdirs()
            java.io.FileOutputStream(java.io.File(dir, "last_session.log"), !truncate).buffered(32768)
        } catch (_: Throwable) {
            null
        }
    }

    private fun resetSessionLogFile() {
        synchronized(logLock) {
            openSessionLogFileLocked(truncate = true)
        }
    }

    private val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val renderedFrames = AtomicInteger(0)

    fun bindContext(context: Context) {
        val app = context.applicationContext
        appContext = app
        mainSystemLogEnabled = GameConfigManager.isMainSystemLogEnabled(app)
        gpuDriverLogEnabled = GameConfigManager.isGpuDriverLogEnabled(app)
        gpuLogVersion.incrementAndGet()
    }

    fun isMainSystemLogEnabled(): Boolean = mainSystemLogEnabled

    fun isGpuDriverLogEnabled(): Boolean = gpuDriverLogEnabled

    fun getGpuLogVersion(): Long = gpuLogVersion.get()

    fun setMainSystemLogEnabled(enabled: Boolean) {
        mainSystemLogEnabled = enabled
        synchronized(logLock) {
            if (!enabled) {
                try { sessionLogOut?.close() } catch (_: Throwable) {}
                sessionLogOut = null
                sessionLogOpenAttempted = false
            } else {
                sessionLogOpenAttempted = false
            }
        }
    }

    fun setGpuDriverLogEnabled(enabled: Boolean) {
        gpuDriverLogEnabled = enabled
        gpuLogVersion.incrementAndGet()
    }

    fun clearMainSystemLogs() {
        synchronized(logLock) {
            mainSystemLogs.clear()
            try { sessionLogOut?.close() } catch (_: Throwable) {}
            sessionLogOut = null
            sessionLogOpenAttempted = false
            try {
                java.io.File("/storage/emulated/0/PGPS4/last_session.log").delete()
            } catch (_: Throwable) {}
        }
    }

    fun clearGpuDriverLogs() {
        synchronized(logLock) {
            gpuDriverLogs.clear()
            lastGpuLineRaw = ""
            lastGpuRepeatCount = 1
        }
        gpuLogVersion.incrementAndGet()
    }

    private fun stripAnsi(line: String): String {
        return if (line.indexOf('\u001B') >= 0) ansiEscapeRegex.replace(line, "") else line
    }

    private fun isGpuOrDriverLogLine(clean: String): Boolean {
        if (clean.isBlank()) return false
        if ("regmem_stall" in clean || "BACHATA_BLOCK_DIAG" in clean ||
            "low system memory" in clean || "VK_ERROR" in clean) return true
        if (clean.contains("[Kernel.Fs]") ||
            clean.contains("[Lib.AudioOut]") ||
            clean.contains("[GGPS4-AUDIO]") ||
            clean.contains("[PGPS4-AUDIO]") ||
            clean.contains("[Lib.Pad]") ||
            clean.contains("BACHATA_INPUT") ||
            clean.contains("[Lib.VideoOut]") ||
            clean.contains("sceVideoOutSubmitFlip") ||
            clean.contains("[Kernel.Pthread]") ||
            clean.contains("[Kernel.Event]") ||
            clean.contains("[Lib.SysModule]") ||
            clean.contains("[Lib.Np") ||
            clean.contains("[Lib.Net]") ||
            clean.contains("[Lib.Http]") ||
            clean.contains("[Lib.Ssl2]") ||
            clean.contains("[Lib.Ajm]") ||
            clean.contains("[Lib.UserService]") ||
            clean.contains("[Lib.AppContent]") ||
            clean.contains("[Lib.SystemService]") ||
            clean.contains("Skipped ") ||
            (clean.contains("EVENT Frame") && !clean.contains("EVENT FrameGen"))
        ) {
            return false
        }
        return clean.contains("[PGPS4-BIONIC]") || clean.contains("[PGPS4-Display]") || clean.contains("[Render.Vulkan]") ||
            clean.contains("[Render]") ||
            clean.contains("[PGPS4-FG]") ||
            clean.contains("[PGPS4-FPS]") ||
            clean.contains("[PGPS4-DISPLAY]") ||
            clean.contains("EVENT FrameGen") ||
            clean.contains("Vulkan", ignoreCase = true) ||
            clean.contains("Turnip", ignoreCase = true) ||
            clean.contains("freedreno", ignoreCase = true) ||
            clean.contains("Adreno", ignoreCase = true) ||
            clean.contains("VK_ERROR", ignoreCase = true) ||
            clean.contains("DEVICE_LOST", ignoreCase = true) ||
            clean.contains("device lost", ignoreCase = true) ||
            clean.contains("pipeline_cache", ignoreCase = true) ||
            clean.contains("texture_cache", ignoreCase = true) ||
            clean.contains("buffer_cache", ignoreCase = true) ||
            clean.contains("shader", ignoreCase = true) ||
            clean.contains("CopyRtToAlias") ||
            clean.contains("CB_SWAP") ||
            clean.contains("CheckUntrackedEdges") ||
            clean.contains("readback", ignoreCase = true) ||
            clean.contains("FmaskDecompress") ||
            clean.contains("ZeroFG", ignoreCase = true) ||
            clean.contains("LSFG", ignoreCase = true) ||
            clean.contains("Swapchain", ignoreCase = true) ||
            clean.contains("VMA ", ignoreCase = true) ||
            clean.contains("CMDPOOL") ||
            clean.contains("Assertion Failed", ignoreCase = true) ||
            clean.contains("Rejecting ") ||
            clean.contains("Skipping dispatch") ||
            clean.contains("Process exited") ||
            clean.contains("[PGPS4-BIONIC] ERROR") ||
            clean.contains("[PGPS4-BIONIC] EXCEPTION")
    }

    private fun appendBridgeLog(line: String) {
        val wantMain = mainSystemLogEnabled
        val wantGpu = gpuDriverLogEnabled
        if (!wantMain && !wantGpu) return

        if (!wantMain && ("ApplyDueLabelRetirement" in line || "BACHATA_INPUT" in line)) return
        val clean = stripAnsi(line).trimEnd()
        if (clean.isEmpty()) return

        var gpuUpdated = false
        synchronized(logLock) {
            if (wantMain) {
                mainSystemLogs.addLast(clean)
                while (mainSystemLogs.size > 600) {
                    mainSystemLogs.removeFirst()
                }
                if (sessionLogOut == null && !sessionLogOpenAttempted) {
                    openSessionLogFileLocked(truncate = false)
                }
                try {
                    sessionLogOut?.write((clean + "\n").toByteArray(Charsets.UTF_8))
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastFlushMs >= 500L || clean.contains("Process exited") ||
                        clean.contains("regmem_stall") || clean.contains("<Critical>")) {
                        sessionLogOut?.flush()
                        lastFlushMs = now
                    }
                } catch (_: Throwable) {}
            }
            if (wantGpu && isGpuOrDriverLogLine(clean)) {
                if (clean == lastGpuLineRaw && gpuDriverLogs.isNotEmpty()) {
                    lastGpuRepeatCount++
                    gpuDriverLogs.removeLast()
                    gpuDriverLogs.addLast("$clean  [x$lastGpuRepeatCount]")
                } else {
                    lastGpuLineRaw = clean
                    lastGpuRepeatCount = 1
                    gpuDriverLogs.addLast(clean)
                    while (gpuDriverLogs.size > 300) {
                        gpuDriverLogs.removeFirst()
                    }
                }
                gpuUpdated = true
            }
        }
        if (gpuUpdated) {
            gpuLogVersion.incrementAndGet()
        }
    }

    fun getMainSystemLogText(): String {
        synchronized(logLock) {
            if (mainSystemLogs.isEmpty()) {
                return if (mainSystemLogEnabled) {
                    "[MAIN LOG: ON] Waiting for full system/boot logs..."
                } else {
                    "[MAIN LOG: OFF] 0% CPU load. Enable 'Main System Log' toggle above to capture full boot, kernel, audio, FEX & GPU logs."
                }
            }
            return mainSystemLogs.joinToString("\n")
        }
    }

    fun getGpuDriverLogText(): String {
        synchronized(logLock) {
            if (gpuDriverLogs.isEmpty()) {
                return if (gpuDriverLogEnabled) {
                    "[GPU/DRIVER LOG: ON] Listening for Vulkan, Turnip/Adreno driver, shader stutter, readback & ZeroFG events..."
                } else {
                    "[GPU/DRIVER LOG: OFF] 0% CPU load. Enable 'GPU & Driver Log' toggle in Sidebar or Main Logs tab to capture graphic glitches & stutters."
                }
            }
            return gpuDriverLogs.joinToString("\n")
        }
    }

    fun getBridgeLogText(): String = getGpuDriverLogText()

    fun titleKey(bin: Ps4BinaryInfo): String =
        (bin.sfoTitleId?.takeIf { it.isNotBlank() } ?: bin.name.substringBefore('/'))
            .replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "CUSA00000" }

    fun startSession(
        bin: Ps4BinaryInfo,
        pgps4Root: File,
        appFilesDir: File,
        surface: Surface
    ): Result<ActiveGameSessionInfo> {
        runtimeExitCode = null
        lastWaitMs = -10000L
        val ebootPath = bin.filePath
            ?: return Result.failure(IllegalStateException("Selected game has no local file path"))

        val ctx = appContext
            ?: return Result.failure(IllegalStateException("App context not bound yet"))

        val ebootFile = File(ebootPath)
        val gameDir = ebootFile.parentFile ?: pgps4Root
        val title = bin.sfoTitle ?: bin.sfoTitleId ?: bin.name
        val safeId = titleKey(bin)

        val sessionDir = File(pgps4Root, "sessions/$safeId").apply { mkdirs() }
        activeSurface = surface
        mainSystemLogEnabled = GameConfigManager.isMainSystemLogEnabled(ctx)
        gpuDriverLogEnabled = GameConfigManager.isGpuDriverLogEnabled(ctx)
        synchronized(logLock) {
            mainSystemLogs.clear()
            gpuDriverLogs.clear()
            lastGpuLineRaw = ""
            lastGpuRepeatCount = 1
            sessionLogOpenAttempted = false
        }
        gpuLogVersion.incrementAndGet()
        lastPressedButtons = emptySet()
        renderedFrames.set(0)

        val ps4Game = Ps4Game(
            titleId = safeId,
            title = title,
            gameDir = gameDir,
            ebootFile = ebootFile,
            appVer = ""
        )

        if (BionicRuntimeClient.isAvailable(ctx)) {
            fexOutputNote = "Direct Bionic ARM64-FEX: Booting $safeId..."
            resetSessionLogFile()
            val runtimeRoot = File(ctx.filesDir, "runtime").apply { mkdirs() }
            File(runtimeRoot, ".local/share/shadPS4/sys_modules").mkdirs()
            File(runtimeRoot, ".config/shadPS4").mkdirs()
            File(runtimeRoot, ".cache/shadPS4").mkdirs()
            val tmpDir = File(runtimeRoot, "tmp").apply { mkdirs() }
            val shaderCache = File(runtimeRoot, ".cache/mesa_shader_cache").apply { mkdirs() }

            // Stage game sce_module/*.prx files
            val gameSceMod = listOf(File(gameDir, "sce_module"), File(ebootFile.parentFile, "sce_module"))
                .firstOrNull { it.isDirectory }
            val sysTargets = listOf(
                File(runtimeRoot, ".local/share/shadPS4/sys_modules"),
                File(runtimeRoot, "user/sys_modules")
            )
            val staged = mutableListOf<String>()
            if (gameSceMod != null) {
                gameSceMod.listFiles { f -> f.isFile && f.name.endsWith(".prx", true) }?.forEach { prx ->
                    sysTargets.forEach { dst ->
                        try {
                            dst.mkdirs()
                            val outF = File(dst, prx.name)
                            if (!outF.exists() || outF.length() != prx.length()) prx.copyTo(outF, true)
                        } catch (_: Throwable) {}
                    }
                    staged.add(prx.name)
                }
            }
            try { GameConfigManager.applyConfigToShadPs4(ctx, runtimeRoot, safeId) } catch (_: Throwable) {}

            resetFpsTracker()
            val titleCompat = GameConfigManager.useTitleCompat(ctx, safeId)
            val thermalProfile = if (titleCompat) "compat" else GameConfigManager.getThermalProfile(ctx)
            val cb = GameConfigManager.captainMode(ctx, safeId)
            val wantAnyLog = mainSystemLogEnabled || gpuDriverLogEnabled || cb != "Off"
            val vblankFreq = GameConfigManager.getEffectiveVblankFrequency(ctx, safeId)
            val fgMode = GameConfigManager.getEffectiveFrameGenMode(ctx, safeId)
            val targetHz = GameConfigManager.frameGenTargetHz(vblankFreq, fgMode)
            val refreshMilliHz = targetHz * 1000
            val effectivePacerFps = if (titleCompat) 0 else GameConfigManager.globalFpsTarget(ctx)
            val drvMode = RuntimeEngine.getDriverMode(ctx)
            val bootCfg = GameConfigManager.loadConfig(ctx, safeId)
            appendBridgeLog("[PGPS4-Display] Global request ${bootCfg.internalScreenWidth}x${bootCfg.internalScreenHeight} | Output ${bootCfg.windowWidth}x${bootCfg.windowHeight} | FPS target=$effectivePacerFps (0=auto)")
            appendBridgeLog("[PGPS4-BIONIC] Title=$safeId Compatibility=$titleCompat RB=${bootCfg.readbacksMode} CopyBuf=${bootCfg.copyGPUBuffers} VBlank=$vblankFreq")
            val effectivePresent = GameConfigManager.resolvePresentMode(bootCfg.presentMode, thermalProfile, vblankFreq)
            val wsiPresentMode = when (effectivePresent) {
                "Fifo" -> "fifo"
                "Mailbox" -> "mailbox"
                "Immediate" -> "immediate"
                "FifoRelaxed" -> "fifo_relaxed"
                else -> "auto"
            }
            val fexMaxInst = if (bootCfg.fexMaxInst > 0) bootCfg.fexMaxInst.toString() else when (thermalProfile) {
                "cool" -> "2000"
                "balanced", "compat" -> "2500"
                else -> "5000"
            }
            val envList = mutableListOf(
                "HOME=${runtimeRoot.absolutePath}",
                "XDG_DATA_HOME=${File(runtimeRoot, ".local/share").absolutePath}",
                "XDG_CONFIG_HOME=${File(runtimeRoot, ".config").absolutePath}",
                "XDG_CACHE_HOME=${File(runtimeRoot, ".cache").absolutePath}",
                "XDG_RUNTIME_DIR=${tmpDir.absolutePath}",
                "TMPDIR=${tmpDir.absolutePath}",
                "PGPS4_THERMAL_PROFILE=${if (thermalProfile == "compat") "balanced" else thermalProfile}",
                "PGPS4_SKIP_PACER=${if (thermalProfile == "compat") 1 else 0}",
                "BACHATA_DISPLAY_REFRESH_MILLIHZ=$refreshMilliHz",
                "BACHATA_HOTPATH_LOGGING=${if (wantAnyLog) "1" else "0"}",
                "SDL_ANDROID_LOW_LATENCY_AUDIO=1",
                "BACHATA_ALSA_SOCKET=${File(runtimeRoot, "audio.sock").absolutePath}",
                "MESA_SHADER_CACHE_DIR=${shaderCache.absolutePath}",
                "MESA_SHADER_CACHE_MAX_SIZE=2G",
                "MESA_SHADER_CACHE_DISABLE=false",
                "MESA_DISK_CACHE_SINGLE_FILE=1",
                "FEX_MULTIBLOCK=${if (bootCfg.fexMultiblock) "1" else "0"}",
                "FEX_TSOENABLED=${if (bootCfg.fexTso) "1" else "0"}",
                "FEX_HALFBARRIERTSOENABLED=${if (bootCfg.fexTso) "1" else "0"}",
                "FEX_VECTORTSOENABLED=0",
                "FEX_MEMCPYSETTSOENABLED=0",
                "FEX_X87REDUCEDPRECISION=${if (bootCfg.fexX87Reduced) "1" else "0"}",
                "FEX_DYNAMICL1CACHE=1",
                "FEX_MAXINST=$fexMaxInst",
                "FEX_SMCCHECKS=mtrack",
                "FEX_DISABLETELEMETRY=1",
                "FEX_SILENTLOG=${if (wantAnyLog) "0" else "1"}"
            )
            if (wsiPresentMode != "auto") {
                envList.add("MESA_VK_WSI_PRESENT_MODE=$wsiPresentMode")
            }
            if (fgMode == "2x" || fgMode == "2x_hq") {
                val zfgEngine = if (fgMode == "2x_hq") "zerofg-quality" else "zerofg"
                envList.add("BACHATA_FG_ENGINE=$zfgEngine")
                envList.add("BACHATA_LSFG_MODE=2x")
                appendBridgeLog("[PGPS4-FG] Engine=$zfgEngine | Mode=2x | Target=${targetHz}Hz | Thermal=$thermalProfile | WSI=$wsiPresentMode")
            } else {
                appendBridgeLog("[PGPS4-FG] FrameGen=OFF | VBlank=${vblankFreq}Hz | Thermal=$thermalProfile | WSI=$wsiPresentMode")
            appendBridgeLog(GameConfigManager.getActiveConfigSummary(ctx, safeId))
            }

            // If Turnip mode selected and Bionic Turnip zip exists, extract and configure BACHATA_VULKAN_*
            var vkLabel = "System Adreno Vulkan (Direct Bionic)"
            if (drvMode == "turnip") {
                try {
                    val tmpDir = File(ctx.cacheDir, "bionic_vk_tmp").apply { mkdirs() }
                    val selectedSo = GameConfigManager.getActiveTurnipFile(ctx)
                    val soFile: File? = if (selectedSo != null && selectedSo.exists() && selectedSo.length() > 1024) {
                        selectedSo.setExecutable(true, false)
                        selectedSo
                    } else {
                        val bDir = File(ctx.filesDir, "bionic_turnip").apply { mkdirs() }
                        var fallbackSo = bDir.listFiles()?.firstOrNull { it.name.endsWith(".so") && it.length() > 1024 }
                        if (fallbackSo == null) {
                            ctx.assets.open("drivers/turnip-main-27.0-f2ccbe6-bionic.zip").use { raw ->
                                java.util.zip.ZipInputStream(java.io.BufferedInputStream(raw)).use { zis ->
                                    var entry = zis.nextEntry
                                    while (entry != null) {
                                        if (!entry.isDirectory && entry.name.endsWith(".so")) {
                                            val out = File(bDir, File(entry.name).name)
                                            java.io.FileOutputStream(out).use { fos -> zis.copyTo(fos) }
                                            out.setExecutable(true, false)
                                            fallbackSo = out
                                            break
                                        }
                                        zis.closeEntry()
                                        entry = zis.nextEntry
                                    }
                                }
                            }
                        }
                        fallbackSo
                    }

                    if (soFile != null && soFile.exists()) {
                        val drvDir = soFile.parentFile!!
                        val drvDirSlash = drvDir.absolutePath.trimEnd('/') + "/"
                        val tmpDirSlash = tmpDir.absolutePath.trimEnd('/') + "/"
                        val loadMech = GameConfigManager.getVulkanLoadMechanism(ctx)
                        val sha256 = GameConfigManager.sha256Hex(soFile)
                        envList.add("BACHATA_VULKAN_FRONTEND=bionic")
                        envList.add("BACHATA_VULKAN_DRIVER_DIR=$drvDirSlash")
                        envList.add("BACHATA_VULKAN_DRIVER_NAME=${soFile.name}")
                        envList.add("BACHATA_VULKAN_TMPDIR=$tmpDirSlash")
                        if (sha256.isNotEmpty()) {
                            envList.add("BACHATA_VULKAN_LIBRARY_SHA256=$sha256")
                        }
                        if (loadMech == "direct-icd") {
                            envList.add("BACHATA_VULKAN_LOAD_MECHANISM=direct-icd")
                        }
                        vkLabel = "Custom Turnip [$loadMech] (${drvDir.name}/${soFile.name}, ${soFile.length() / 1024} KB)"
                    }
                } catch (t: Throwable) {
                    appendBridgeLog("[PGPS4-BIONIC] Turnip Bionic fallback to System Vulkan: ${t.message}")
                }
            }

            appendBridgeLog("[PGPS4-BIONIC] Engine: Bachata S4 Direct Android Bionic (:native_runtime)")
            appendBridgeLog("[PGPS4-BIONIC] Vulkan: $vkLabel | LLE PRX: ${if (staged.isEmpty()) "none" else staged.joinToString(", ")}")
            appendBridgeLog("[PGPS4-BIONIC] Game: $title ($safeId) -> $ebootPath")

            val bachataStorageRoot = File(ctx.filesDir, "bachata_runtime").apply { mkdirs() }
            try { GameConfigManager.applyConfigToShadPs4(ctx, bachataStorageRoot, safeId) } catch (_: Throwable) {}
        val (ctrlSock, ctrlContract) = BachataControlServer.start(bachataStorageRoot) { appendBridgeLog(it) }
        BachataControlServer.setTargetRefreshHz(refreshMilliHz / 1000)
        val patchPrep = try {
            XmlPatchManager.preparePatchSessionForBoot(ctx, bachataStorageRoot, safeId, gameDir)
        } catch (t: Throwable) {
            appendBridgeLog("[PGPS4-PATCH] Session prep note: ${t.message}")
            null
        }
        patchPrep?.logs?.forEach { appendBridgeLog(it) }
        val argvList = mutableListOf(
            "shadps4",
            "--bachata-storage-root", bachataStorageRoot.absolutePath,
            "--bachata-socket", ctrlSock,
            "--bachata-contract", ctrlContract
        )
        if (!patchPrep?.sessionPath.isNullOrBlank()) {
            argvList.add("--patch-session")
            argvList.add(patchPrep!!.sessionPath!!)
        }
        argvList.add("--game")
        argvList.add(ebootFile.absolutePath)
        val argv = argvList.toTypedArray()
            val probe = if (cb != "Off") CaptainProbe(ctx, safeId, cb, vkLabel.substringBefore(" ("),
                "${bootCfg.windowWidth}x${bootCfg.windowHeight}") else null
            BionicRuntimeClient.start(
                context = ctx,
                surface = surface,
                argv = argv,
                envp = envList.toTypedArray(),
                workDir = runtimeRoot.absolutePath,
                initialFpsLimit = effectivePacerFps,
                onLog = { line ->
                    probe?.record(line)
                    if (line.contains("regmem_stall")) lastWaitMs = android.os.SystemClock.elapsedRealtime()
                    if (line.startsWith("PGPS4_SC_FPS=")) {
                        onSwapchainFpsSample(line.substringAfter("PGPS4_SC_FPS="))
                    } else if (line.contains("BACHATA_PRESENT_TRACE")) {
                        if (line.contains("stage=present_done") && !line.contains("ok=false") && !line.contains("ok=0")) {
                            recordPresentedFrame()
                        }
                    } else {
                        appendBridgeLog(line)
                        if (line.contains("BIONIC") || line.contains("Vulkan") || line.contains("ERROR", true) || line.contains("exited")) {
                            fexOutputNote = line.take(78)
                        }
                    }
                },
                onExit = { code ->
                    probe?.record("exit=$code")
                    runtimeExitCode = code
                    fexOutputNote = "Bionic shadPS4 exited (code=$code)"
                    appendBridgeLog(if (code == -2) "[PGPS4-BIONIC] Service disconnected. Android exit reason pending."
                        else "[PGPS4-BIONIC] Process exited with code $code")
                }
            )

            return Result.success(
                ActiveGameSessionInfo(
                    title = title,
                    titleId = safeId,
                    ebootPath = ebootPath,
                    sessionDir = sessionDir.absolutePath,
                    bootSummary = "Session:LIVE (Direct Bionic)",
                    fexBridgeNote = fexOutputNote
                )
            )
        }

        fexOutputNote = "Vortek + ARM64 FEX: Booting $safeId..."
        resetSessionLogFile()
        appendBridgeLog("[PGPS4] Launching Vortek + X11 + shadps4-arm64-fex")
        appendBridgeLog("[PGPS4] Game: $title ($safeId) -> $ebootPath")

        RuntimeEngine.launchGame(
            context = ctx,
            game = ps4Game,
            onLog = { line ->
                appendBridgeLog(line)
                if (line.contains("Vortek") || line.contains("Seccomp") || line.contains("Booting") ||
                    line.contains("extract", true) || line.contains("exited") || line.contains("ERROR", true)) {
                    fexOutputNote = line.take(76)
                }
            },
            onFrameReady = { bmp ->
                drawBitmapToSurface(bmp)
            },
            onExit = { code ->
                fexOutputNote = "shadPS4 exited (code=$code)"
                appendBridgeLog("[PGPS4] Process exited with code $code")
            }
        )

        return Result.success(
            ActiveGameSessionInfo(
                title = title,
                titleId = safeId,
                ebootPath = ebootPath,
                sessionDir = sessionDir.absolutePath,
                bootSummary = "Session:LIVE (Vortek + ARM64-FEX)",
                fexBridgeNote = fexOutputNote
            )
        )
    }

    private fun drawBitmapToSurface(bitmap: Bitmap) {
        try {
            val surf = activeSurface ?: return
            if (!surf.isValid || bitmap.isRecycled) return
            val canvas = surf.lockCanvas(null) ?: return
            try {
                val dst = Rect(0, 0, canvas.width, canvas.height)
                canvas.drawBitmap(bitmap, null, dst, framePaint)
                recordPresentedFrame()
                val count = renderedFrames.incrementAndGet()
                if (count == 1) {
                    appendBridgeLog("[PGPS4-DISPLAY] First Vortek frame drawn (${bitmap.width}x${bitmap.height} -> ${canvas.width}x${canvas.height})")
                    fexOutputNote = "Vortek Display LIVE (${bitmap.width}x${bitmap.height})"
                }
            } finally {
                surf.unlockCanvasAndPost(canvas)
            }
        } catch (t: Throwable) {
            if (renderedFrames.get() == 0) {
                appendBridgeLog("[PGPS4-DISPLAY] Surface draw error: ${t.message}")
            }
        } finally {
            try {
                if (!bitmap.isRecycled) bitmap.recycle()
            } catch (_: Exception) {}
        }
    }

    fun stopSession(): String {
        synchronized(logLock) {
            try { sessionLogOut?.close() } catch (_: Exception) {}
            sessionLogOut = null
            sessionLogOpenAttempted = true
        }
        resetFpsTracker()
        activeSurface = null
        lastPressedButtons = emptySet()
        BachataControlServer.stop()
        BionicRuntimeClient.stop(appContext)
        RuntimeEngine.stopGame()
        fexOutputNote = "Vortek + ARM64 FEX: Stopped"
        return "Stopped"
    }


    @Volatile private var lastWaitMs = -10000L
    fun recentGpuWait(): Boolean = android.os.SystemClock.elapsedRealtime() - lastWaitMs < 4000L
    private val fpsLockObj = Any()
    private val frameTimestampsNs = LongArray(256)
    private var frameWriteIdx = 0
    private var frameSampleCount = 0
    @Volatile private var liveFps: Float = 0f
    @Volatile private var liveFrameTimeMs: Float = 0f
    @Volatile private var lastFrameNs: Long = 0L
    @Volatile private var liveSwapchainFps: Float = 0f
    @Volatile private var liveSwapchainFrameMs: Float = 0f
    @Volatile private var lastSwapchainSampleNs: Long = 0L

    private fun resetFpsTracker() {
        synchronized(fpsLockObj) {
            frameWriteIdx = 0
            frameSampleCount = 0
            liveFps = 0f
            liveFrameTimeMs = 0f
            lastFrameNs = 0L
            liveSwapchainFps = 0f
            liveSwapchainFrameMs = 0f
            lastSwapchainSampleNs = 0L
            liveFrameGenState = ""
        }
    }

    private fun onSwapchainFpsSample(payload: String) {
        val parts = payload.trim().split("|")
        if (parts.size < 2) return
        val fps = parts[0].toFloatOrNull() ?: return
        val ms = parts[1].toFloatOrNull() ?: if (fps > 0.1f) (1000f / fps) else 0f
        if (fps > 0.1f) {
            liveSwapchainFps = fps.coerceIn(0f, 240f)
            liveSwapchainFrameMs = ms.coerceIn(0f, 1000f)
            lastSwapchainSampleNs = System.nanoTime()
        }
    }

    private fun recordPresentedFrame() {
        val now = System.nanoTime()
        synchronized(fpsLockObj) {
            val prev = lastFrameNs
            lastFrameNs = now
            if (prev > 0L && now > prev) {
                val dtMs = (now - prev) / 1_000_000f
                liveFrameTimeMs = if (liveFrameTimeMs <= 0f) dtMs else (liveFrameTimeMs * 0.8f + dtMs * 0.2f)
            }
            frameTimestampsNs[frameWriteIdx] = now
            frameWriteIdx = (frameWriteIdx + 1) % frameTimestampsNs.size
            if (frameSampleCount < frameTimestampsNs.size) frameSampleCount++

            val cutoff = now - 1_000_000_000L
            var inWindow = 0
            var oldest = now
            for (i in 0 until frameSampleCount) {
                val ts = frameTimestampsNs[i]
                if (ts >= cutoff) {
                    inWindow++
                    if (ts < oldest) oldest = ts
                }
            }
            val spanSec = (now - oldest) / 1_000_000_000f
            liveFps = when {
                inWindow >= 2 && spanSec >= 0.15f -> ((inWindow - 1) / spanSec).coerceIn(0f, 240f)
                inWindow >= 1 && liveFrameTimeMs > 0.5f -> (1000f / liveFrameTimeMs).coerceIn(0f, 240f)
                else -> 0f
            }
        }
    }

    private val statePattern = Regex("""state=([A-Za-z0-9_]+)""")
    private val activePattern = Regex("""active=([A-Za-z0-9_]+)""")
    private val ctrlFpsRegex = Regex("""(?:output_?fps|source_?fps|fps)=([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
    private val ctrlMsRegex = Regex("""(?:frame_?time_?ms|frametime_?ms)=([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)

    @Volatile
    private var liveFrameGenState: String = ""

    fun getLiveFrameGenState(): String = liveFrameGenState

    fun onControlFrameGenEvent(line: String) {
        val stateMatch = statePattern.find(line)?.groupValues?.get(1)
        val activeMatch = activePattern.find(line)?.groupValues?.get(1)
        liveFrameGenState = when {
            !stateMatch.isNullOrBlank() -> stateMatch
            activeMatch == "true" || activeMatch == "1" -> "active"
            else -> "on"
        }
    }

    fun onControlFrameEvent(line: String) {
        val fpsMatch = ctrlFpsRegex.find(line)
        if (fpsMatch != null) {
            val parsedFps = fpsMatch.groupValues[1].toFloatOrNull()
            if (parsedFps != null && parsedFps >= 0f) {
                val parsedMs = ctrlMsRegex.find(line)?.groupValues?.getOrNull(1)?.toFloatOrNull()
                    ?: if (parsedFps > 0.1f) (1000f / parsedFps) else 0f
                synchronized(fpsLockObj) {
                    lastFrameNs = System.nanoTime()
                    liveFps = parsedFps.coerceIn(0f, 240f)
                    liveFrameTimeMs = parsedMs.coerceIn(0f, 1000f)
                }
                return
            }
        }
        recordPresentedFrame()
    }

    fun getLiveFps(): Float {
        val now = System.nanoTime()
        val scLast = lastSwapchainSampleNs
        if (scLast != 0L && (now - scLast) <= 1_500_000_000L && liveSwapchainFps > 0.1f) {
            return liveSwapchainFps
        }
        val last = lastFrameNs
        if (last == 0L || (now - last) > 1_500_000_000L) return 0f
        return liveFps
    }

    fun getLiveBaseFps(): Float {
        val last = lastFrameNs
        if (last == 0L || (System.nanoTime() - last) > 1_500_000_000L) return 0f
        return liveFps
    }

    fun getLiveFrameTimeMs(): Float {
        val now = System.nanoTime()
        val scLast = lastSwapchainSampleNs
        if (scLast != 0L && (now - scLast) <= 1_500_000_000L && liveSwapchainFrameMs > 0.1f) {
            return liveSwapchainFrameMs
        }
        val last = lastFrameNs
        if (last == 0L || (now - last) > 1_500_000_000L) return 0f
        return liveFrameTimeMs
    }

    fun getFexBridgeNote(): String = fexOutputNote

    private fun buttonToXKeycode(btn: String): XKeycode? {
        val keyName = when (btn) {
            "Cross (X)" -> "KEY_J"
            "Circle (O)" -> "KEY_K"
            "Square" -> "KEY_I"
            "Triangle" -> "KEY_L"
            "D-Up" -> "KEY_UP"
            "D-Down" -> "KEY_DOWN"
            "D-Left" -> "KEY_LEFT"
            "D-Right" -> "KEY_RIGHT"
            "Options" -> "KEY_ENTER"
            "Share" -> "KEY_SPACE"
            "L1" -> "KEY_Q"
            "R1" -> "KEY_U"
            "L2" -> "KEY_E"
            "R2" -> "KEY_O"
            "L3" -> "KEY_X"
            "R3" -> "KEY_M"
            else -> return null
        }
        return XKeycode.values().firstOrNull { it.name == keyName }
    }

    fun pushPad(state: DualShockState) {
        val nowPressed = state.pressedButtons
        val newlyPressed = nowPressed - lastPressedButtons
        val newlyReleased = lastPressedButtons - nowPressed
        lastPressedButtons = nowPressed

        for (b in newlyPressed) {
            buttonToXKeycode(b)?.let { RuntimeEngine.sendKey(it, true) }
        }
        for (b in newlyReleased) {
            buttonToXKeycode(b)?.let { RuntimeEngine.sendKey(it, false) }
        }

        val mask = nowPressed.fold(0) { acc, b ->
            acc or DualShockInputMapper.orbisMaskForButton(b)
        }
        val lxB = ((state.lx * 127f) + 128f).toInt().coerceIn(0, 255)
        val lyB = ((state.ly * 127f) + 128f).toInt().coerceIn(0, 255)
        val rxB = ((state.rx * 127f) + 128f).toInt().coerceIn(0, 255)
        val ryB = ((state.ry * 127f) + 128f).toInt().coerceIn(0, 255)
        val l2B = (state.l2 * 255f).toInt().coerceIn(0, 255)
        val r2B = (state.r2 * 255f).toInt().coerceIn(0, 255)
        try {
            NativeRuntimeBridge.updatePadState(mask, lxB, lyB, rxB, ryB, l2B, r2B)
            NativeRuntimeBridge.pushSessionPad(mask, lxB, lyB, rxB, ryB, l2B, r2B)
        } catch (_: Exception) {}
    }
}

// Bounded summary of observable native events. No file paths or button history.
private class CaptainProbe(context: Context, id: String, mode: String, driver: String, output: String) {
    private val prefs = context.getSharedPreferences("cb_diagnostics", Context.MODE_PRIVATE)
    private val start = android.os.SystemClock.elapsedRealtime()
    private val header = "Captain Blood / $id / $mode / $output / $driver / ${android.os.Build.MODEL} / ${System.currentTimeMillis()}"
    private var lastSave = -3000L
    private var present = "?"
    private var wait = "-"
    private var waits = 0
    private var trims = 0
    private var fault = "-"
    private var runtimePid = 0
    private var pm4 = 0
    private val actual = linkedMapOf<String, String>()
    private val fields = listOf("GPU readbacksMode", "GPU shouldCopyGPUBuffers", "GPU vblankFrequency", "GPU_Vulkan_Driver")
    private val ansi = Regex("""\x1B\[[0-9;]*m""")
    init { save(0L) }
    private fun save(ms: Long) {
        lastSave = ms
        prefs.edit().putString("report", "$header\nObserved at ${ms}ms, presentId=$present, wait logs=$waits, memory trims=$trims\nRuntime PID=$runtimePid\nCore settings: $actual, PM4 type0 logs=$pm4\nLast wait: $wait\nStatus: $fault").apply()
    }
    @Synchronized fun record(line: String) {
        var urgent = false
        when {
            ":native_runtime PID=" in line -> {
                runtimePid = line.substringAfter(":native_runtime PID=").takeWhile { it.isDigit() }.toIntOrNull() ?: 0
                urgent = true
            }
            "PM4 type 0 register write" in line -> { pm4++; urgent = pm4 == 1 }
            "[Bachata.Crash]" in line && "signal=" in line -> {
                fault = line.substringAfter("signal=").take(80).let { "signal=$it" }
                urgent = true
            }
            "Unhandled access violation" in line -> { fault += " access violation"; urgent = true }
            "[Config]" in line || "GPU_Vulkan_Driver:" in line -> {
                val key = fields.firstOrNull { "$it:" in line } ?: return
                actual[key] = ansi.replace(line.substringAfter("$key:").trim(), "").take(80)
                urgent = true
            }
            "regmem_stall" in line -> {
                wait = line.substringAfter("regmem_stall").take(200)
                waits++
                urgent = waits == 1
            }
            "FRAME_SLOT_ACQUIRE" in line -> present = line.substringAfter("presentId=", "?").substringBefore(' ')
            "low system memory" in line -> trims++
            "VK_ERROR_DEVICE_LOST" in line -> { fault = "VK_ERROR_DEVICE_LOST"; urgent = true }
            "VK_ERROR_OUT_OF" in line -> { fault = "Vulkan allocation error"; urgent = true }
            line.startsWith("exit=") -> { fault = "$fault $line"; urgent = true }
            else -> return
        }
        val ms = android.os.SystemClock.elapsedRealtime() - start
        if (urgent || ms - lastSave >= 2000L) save(ms)
    }
}

// Match a disconnected runtime against the saved session. This also works with
// CB2's timestamped report when the OS still has the record after an update.
internal object CaptainExit {
    private val busy = java.util.concurrent.atomic.AtomicBoolean()
    private fun details(ctx: Context, report: String): String {
        if (!report.contains("exit=-2")) return "No disconnect recorded for this test"
        val start = report.substringBefore('\n').substringAfterLast(" / ").toLongOrNull()
            ?: return "Missing session timestamp"
        val elapsed = report.substringAfter("Observed at ", "").substringBefore("ms").toLongOrNull()
            ?: return "Missing duration"
        val expected = start + elapsed
        val manager = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val pid = report.substringAfter("Runtime PID=", "").substringBefore('\n').toIntOrNull() ?: 0
        val matches = manager.getHistoricalProcessExitReasons(ctx.packageName, pid, 32).filter {
            it.processName == ctx.packageName + ":native_runtime" &&
                it.timestamp >= start && kotlin.math.abs(it.timestamp - expected) <= 5000L &&
                (pid == 0 || it.pid == pid)
        }
        if (matches.size != 1) return "No unique Android exit record. Retry after 5 sec."
        val e = matches.single()
        val reason = when (e.reason) {
            android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
            android.app.ApplicationExitInfo.REASON_CRASH -> "Java crash"
            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
            android.app.ApplicationExitInfo.REASON_SIGNALED -> "signal"
            android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
            android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "self exit"
            android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "user requested"
            else -> "other"
        }
        val summary = "Android: $reason (${e.reason}), status=${e.status}, RSS=${e.rss} KB, PSS=${e.pss} KB"
        if (e.reason != android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) return summary
        val trace = try {
            e.traceInputStream?.use { CaptainTrace.summary(it) } ?: "Trace unavailable"
        } catch (_: Exception) { "Trace unreadable" }
        return "$summary\n$trace"
    }

    fun copy(context: Context) {
        val ctx = context.applicationContext
        val report = ctx.getSharedPreferences("cb_diagnostics", Context.MODE_PRIVATE)
            .getString("report", null)
        if (report == null) {
            android.widget.Toast.makeText(ctx, "No test report", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        if (!busy.compareAndSet(false, true)) return
        Thread({
            val reason = try { details(ctx, report) } catch (_: Exception) { "Exit history unavailable" }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                busy.set(false)
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Captain Blood", "$report\n$reason"))
                android.widget.Toast.makeText(ctx, "Report copied", android.widget.Toast.LENGTH_SHORT).show()
            }
        }, "PGPS4-ExitReport").start()
    }
}
