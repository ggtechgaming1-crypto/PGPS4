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

    @Volatile
    private var activeSurface: Surface? = null

    @Volatile
    private var fexOutputNote: String = "FEX + Vortek Bridge: Ready"

    @Volatile
    private var lastPressedButtons: Set<String> = emptySet()

    private val logLock = Any()
    private val bridgeLogs = java.util.ArrayDeque<String>(320)
    @Volatile private var sessionLogOut: java.io.FileOutputStream? = null

    private fun resetSessionLogFile() {
        try { sessionLogOut?.close() } catch (_: Throwable) {}
        sessionLogOut = try {
            val dir = java.io.File("/storage/emulated/0/PGPS4")
            dir.mkdirs()
            java.io.FileOutputStream(java.io.File(dir, "last_session.log"), false)
        } catch (_: Throwable) {
            null
        }
    }
    private val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val renderedFrames = AtomicInteger(0)

    fun bindContext(context: Context) {
        appContext = context.applicationContext
    }

    private fun appendBridgeLog(line: String) {
        synchronized(logLock) {
            bridgeLogs.addLast(line)
            while (bridgeLogs.size > 300) {
                bridgeLogs.removeFirst()
            }
            try {
                sessionLogOut?.write((line + "\n").toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) {}
        }
    }

    fun getBridgeLogText(): String {
        synchronized(logLock) {
            return if (bridgeLogs.isEmpty()) "[PGPS4] Waiting for Vortek + ARM64-FEX logs..."
            else bridgeLogs.joinToString("\n")
        }
    }

    fun startSession(
        bin: Ps4BinaryInfo,
        pgps4Root: File,
        appFilesDir: File,
        surface: Surface
    ): Result<ActiveGameSessionInfo> {
        val ebootPath = bin.filePath
            ?: return Result.failure(IllegalStateException("Selected game has no local file path"))

        val ctx = appContext
            ?: return Result.failure(IllegalStateException("App context not bound yet"))

        val ebootFile = File(ebootPath)
        val gameDir = ebootFile.parentFile ?: pgps4Root
        val title = bin.sfoTitle ?: bin.sfoTitleId ?: bin.name
        val safeId = (bin.sfoTitleId ?: bin.name.substringBefore('/'))
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "CUSA00000" }

        val sessionDir = File(pgps4Root, "sessions/$safeId").apply { mkdirs() }
        activeSurface = surface
        synchronized(logLock) { bridgeLogs.clear() }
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

            val drvMode = RuntimeEngine.getDriverMode(ctx)
            val envList = mutableListOf(
                "HOME=${runtimeRoot.absolutePath}",
                "XDG_DATA_HOME=${File(runtimeRoot, ".local/share").absolutePath}",
                "XDG_CONFIG_HOME=${File(runtimeRoot, ".config").absolutePath}",
                "XDG_CACHE_HOME=${File(runtimeRoot, ".cache").absolutePath}",
                "XDG_RUNTIME_DIR=${tmpDir.absolutePath}",
                "TMPDIR=${tmpDir.absolutePath}",
                "BACHATA_DISPLAY_REFRESH_MILLIHZ=60000",
                "BACHATA_STAGING_STRICT_BUFFER_CACHE=1",
                "BACHATA_STAGING_STRICT_SCRATCH=1",
                "BACHATA_STAGING_STRICT_STREAM=1",
                "BACHATA_STAGING_FHD_RING=1",
                "BACHATA_JIT_CACHE=1",
                "BACHATA_JIT_WARMUP=1",
                "FEX_MULTIBLOCK=1",
                "FEX_TSOENABLED=1",
                "FEX_HALFBARRIERTSOENABLED=1",
                "FEX_VECTORTSOENABLED=0",
                "FEX_DYNAMICL1CACHE=1",
                "FEX_MAXINST=5000",
                "SDL_ANDROID_LOW_LATENCY_AUDIO=1",
                "MESA_SHADER_CACHE_DIR=${shaderCache.absolutePath}",
                "MESA_SHADER_CACHE_MAX_SIZE=2G"
            )

            // If Turnip mode selected and Bionic Turnip zip exists, extract and configure BACHATA_VULKAN_*
            var vkLabel = "System Adreno Vulkan (Direct Bionic)"
            if (drvMode == "turnip") {
                try {
                    val bDir = File(ctx.filesDir, "bionic_turnip").apply { mkdirs() }
                    var soFile = bDir.listFiles { f -> f.isFile && f.name.endsWith(".so") }?.firstOrNull()
                    if (soFile == null) {
                        ctx.assets.open("drivers/turnip-main-27.0-f2ccbe6-bionic.zip").use { raw ->
                            java.util.zip.ZipInputStream(java.io.BufferedInputStream(raw)).use { zis ->
                                var ze = zis.nextEntry
                                while (ze != null) {
                                    if (!ze.isDirectory && ze.name.endsWith(".so")) {
                                        val out = File(bDir, File(ze.name).name)
                                        java.io.FileOutputStream(out).use { fos -> zis.copyTo(fos, 65536) }
                                        soFile = out
                                        break
                                    }
                                    ze = zis.nextEntry
                                }
                            }
                        }
                    }
                    if (soFile != null) {
                        envList.add("BACHATA_VULKAN_FRONTEND=bionic")
                        envList.add("BACHATA_VULKAN_DRIVER_DIR=${bDir.absolutePath}")
                        envList.add("BACHATA_VULKAN_DRIVER_NAME=${soFile!!.name}")
                        envList.add("BACHATA_VULKAN_TMPDIR=${tmpDir.absolutePath}")
                        vkLabel = "Turnip Bionic (${soFile!!.name})"
                    }
                } catch (t: Throwable) {
                    appendBridgeLog("[PGPS4-BIONIC] Turnip Bionic fallback to System Vulkan: ${t.message}")
                }
            }

            appendBridgeLog("[PGPS4-BIONIC] Engine: Bachata S4 0.2.7 Direct Android Bionic (:native_runtime)")
            appendBridgeLog("[PGPS4-BIONIC] Vulkan: $vkLabel | LLE PRX: ${if (staged.isEmpty()) "none" else staged.joinToString(", ")}")
            appendBridgeLog("[PGPS4-BIONIC] Game: $title ($safeId) -> $ebootPath")

            val argv = arrayOf("shadps4", "--game", ebootFile.absolutePath)
            BionicRuntimeClient.start(
                context = ctx,
                surface = surface,
                argv = argv,
                envp = envList.toTypedArray(),
                workDir = runtimeRoot.absolutePath,
                onLog = { line ->
                    appendBridgeLog(line)
                    if (line.contains("BIONIC") || line.contains("Vulkan") || line.contains("ERROR", true) || line.contains("exited")) {
                        fexOutputNote = line.take(78)
                    }
                },
                onExit = { code ->
                    fexOutputNote = "Bionic shadPS4 exited (code=$code)"
                    appendBridgeLog("[PGPS4-BIONIC] Process exited with code $code")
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
        activeSurface = null
        lastPressedButtons = emptySet()
        BionicRuntimeClient.stop(appContext)
        RuntimeEngine.stopGame()
        fexOutputNote = "Vortek + ARM64 FEX: Stopped"
        return "Stopped"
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
