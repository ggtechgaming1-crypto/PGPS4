package com.ggtech.pgps4

import android.content.Context
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.graphics.Bitmap
import android.os.SystemClock
import com.winlator.xenvironment.components.VortekRendererComponent
import java.io.File
import java.util.zip.ZipInputStream
import org.json.JSONObject

// Separate test package. Only the app's bundled, source-built core is used here.
internal object Cb6Runtime {
    private class Session(val report: Report) {
        var proc: Process? = null
        var x: EmbeddedX11Server? = null
        var renderer: VortekRendererComponent? = null
        var audio: BachataAudioServer? = null
        fun close() {
            runCatching { proc?.destroyForcibly() }
            runCatching { BachataControlServer.stop() }
            runCatching { audio?.stop() }
            runCatching { renderer?.stop() }
            runCatching { x?.stop() }
        }
    }
    @Volatile private var active: Session? = null
    private val installLock = Any()

    // Only look up our own host at report time. The core is a separate process.
    fun savedReport(ctx: Context): String? {
        val snapshot = ctx.getSharedPreferences("cb_diagnostics", Context.MODE_PRIVATE).all
        val text = snapshot["report"] as? String ?: return null
        val pid = snapshot["host_pid"] as? Int ?: return text
        val since = snapshot["started_ms"] as? Long ?: return text
        val last = snapshot["saved_ms"] as? Long ?: return text
        if (pid <= 0 || since > last || pid == android.os.Process.myPid()) return text
        val exit = runCatching {
            ctx.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(ctx.packageName, pid, 4)
                ?.firstOrNull {
                    it.pid == pid && it.processName == ctx.packageName &&
                        it.timestamp in since..(last + 10_000L) &&
                        it.reason in listOf(ApplicationExitInfo.REASON_CRASH_NATIVE,
                            ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_LOW_MEMORY,
                            ApplicationExitInfo.REASON_CRASH)
                }
        }.getOrNull() ?: return text
        val cause = when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
            ApplicationExitInfo.REASON_SIGNALED -> "signal"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
            else -> "app crash"
        }
        return "$text\nHost=$cause / status=${exit.status} / at=${exit.timestamp - since}ms"
    }

    private class Report(ctx: Context, val title: String) {
        val prefs = ctx.getSharedPreferences("cb_diagnostics", Context.MODE_PRIVATE)
        val start = SystemClock.elapsedRealtime()
        val startedWall = System.currentTimeMillis()
        val watchEarlyExit = Cb6GameColors.titleKey(title) == "CUSA50160"
        var critical = ""
        var needAssertionText = false
        var disconnectMs = -1L
        var endMs = -1L
        var stage = "Opening"
        var settings = "-"
        var stopReason = "-"
        var lastComputeWait = "-"
        var core = "-"
        var emit = "-"
        var seen = "-"
        var waitLine = "-"
        var issue = "-"
        var driverTag = "-"
        var link = "not checked"
        var pm4 = 0
        private var uploaded = 0
        private var staged = 0
        private var direct = 0
        private var lastMip = "-"
        private var growths = 0
        private var holds = 0
        private var copies = 0
        private var drops = 0
        private val images = java.util.ArrayDeque<String>()
        var frames = 0
        var lastFrame = 0L
        var lastSave = -3000L
        @Synchronized fun save(force: Boolean = true, persistNow: Boolean = false) {
            val ms = SystemClock.elapsedRealtime() - start
            if (!force && ms - lastSave < 2000L) return
            lastSave = ms
            val msg = "PGPS4 CB6Q / timeline-v1 / $title / glibc ARM64 + Vortek / ${android.os.Build.MODEL}\n" +
                "Stage=$stage / ms=$ms / Vortek frames=$frames lastFrameMs=$lastFrame / type0 lines=$pm4\n" +
                "$settings\n$core\n$emit\n$seen\nLast gfx=$waitLine\nLast compute=$lastComputeWait\n" +
                "JNI=$link\nDriver=$driverTag\nDetail=$issue / End=$stopReason" +
                (if (disconnectMs >= 0) "\nVortek EOF at ${disconnectMs}ms" else "") +
                (if (endMs >= 0) "\nCore exit observed at ${endMs}ms" else "") +
                (if (watchEarlyExit) "\nImage events logged: grow=$growths hold=$holds copy=$copies drop=$drops\nMip growth upload=$uploaded staged=$staged direct=$direct\n$lastMip" else "") +
                (if (images.isEmpty()) "" else "\n" + images.joinToString("\n")) +
                (if (critical.isNotEmpty()) "\nFirst critical=$critical" else "")
            val edit = prefs.edit().putString("report", msg)
                .putInt("host_pid", android.os.Process.myPid())
                .putLong("started_ms", startedWall)
                .putLong("saved_ms", System.currentTimeMillis())
            if (persistNow) edit.commit() else edit.apply()
        }
        @Synchronized fun frame() {
            frames++
            lastFrame = SystemClock.elapsedRealtime() - start
            save(frames == 1)
        }
        @Synchronized fun event(line: String) {
            var important = true
            var persistNow = false
            if (watchEarlyExit) {
                val elapsed = SystemClock.elapsedRealtime() - start
                if (line.startsWith("CB6_MIP ")) {
                    lastMip = "${elapsed}ms ${line.take(155)}"
                    when {
                        "path=upload " in line -> uploaded++
                        "path=staged " in line -> staged++
                        "path=direct " in line -> direct++
                    }
                    save(uploaded + staged + direct == 1 || elapsed - lastSave >= 100L)
                    return
                }
                if (line.startsWith("CB6_COPY ") || line.startsWith("CB6_DROP ") ||
                    line.startsWith("CB6_HOLD ") || line.startsWith("CB6_GROW ") ||
                    line.startsWith("CB6_FAIL ")) {
                    val failed = line.startsWith("CB6_FAIL ")
                    when {
                        line.startsWith("CB6_GROW ") -> growths++
                        line.startsWith("CB6_HOLD ") -> holds++
                        line.startsWith("CB6_COPY ") -> copies++
                        line.startsWith("CB6_DROP ") -> drops++
                        failed && critical.isEmpty() -> critical = "${elapsed}ms ${line.take(140)}"
                    }
                    if (images.size == 8) images.removeFirst()
                    images.addLast("${elapsed}ms ${line.take(140)}")
                    save(failed || images.size == 1 || elapsed - lastSave >= 100L, failed)
                    return
                }
                if (line.startsWith("CB6_STAGE Vortek client closed EOFException")) disconnectMs = elapsed
                if (line.startsWith("CB6_END Core exited ")) {
                    endMs = elapsed
                    persistNow = true
                }
                // The core writes the assertion description on a second line.
                val continuation = needAssertionText && !line.startsWith("CB6_")
                if ((critical.isEmpty() && ("<Critical>" in line || "Assertion Failed!" in line ||
                        "VK_ERROR_DEVICE_LOST" in line)) || continuation) {
                    val summary = line.take(512).replace(Regex("\\u001B\\[[0-9;]*m"), "")
                        .replace(Regex("/(?:data|storage|sdcard|mnt)/\\S+"), "<path>").trim().take(210)
                    if (continuation) critical += " $summary" else critical = "${elapsed}ms $summary"
                    needAssertionText = !continuation && summary.endsWith("Assertion Failed!")
                    persistNow = true
                }
            }
            when {
                line.startsWith("CB6_LINK ") -> link = line.removePrefix("CB6_LINK ").take(700)
                line.startsWith("CB6_END ") -> stopReason = line.removePrefix("CB6_END ").take(80)
                line.startsWith("CB6_DRIVER ") -> driverTag = line.removePrefix("CB6_DRIVER ").take(72)
                line.startsWith("CB6_CONFIG ") -> settings = line.take(140)
                line.startsWith("CB6_ASC ") -> {
                    important = lastComputeWait == "-"
                    lastComputeWait = line.take(185)
                }
                line.startsWith("CB6_CORE ") -> core = line.take(90)
                line.startsWith("CB6_EMIT ") -> emit = line.take(90)
                line.startsWith("CB6_CONSUMED ") -> seen = line.take(90)
                line.startsWith("CB6_WAIT ") -> {
                    important = !waitLine.startsWith("CB6_WAIT ")
                    waitLine = line.take(170)
                }
                line.startsWith("CB6_RESUMED ") -> waitLine = "resumed"
                line.startsWith("CB6_REJECT ") -> issue = line.take(90)
                "PM4 type 0 register write" in line -> { pm4++; important = pm4 == 1 }
                "error while loading shared libraries" in line -> issue = "Missing library " +
                    line.substringAfter("shared libraries: ").substringBefore(":").substringAfterLast('/').take(70)
                "Unhandled access violation" in line -> issue = "Access violation"
                "Failed to connect Bachata runtime socket" in line -> issue = "Input socket unavailable"
                "Invalid PS4 executable" in line -> issue = "Invalid PS4 executable"
                "[PGPS4-CTRL] RX: BACHATA/1 HELLO" in line -> stage = "Control connected"
                "[Vortek] Handshake OK" in line -> stage = "Vortek connected"
                "CB6_STAGE " in line -> stage = line.substringAfter("CB6_STAGE ").take(95)
                else -> if (!persistNow) return
            }
            save(important || persistNow, persistNow)
        }
    }

    // Stage the immutable runtime atomically. User data and caches live outside this directory.
    private fun unpack(ctx: Context): File = synchronized(installLock) {
        val base = File(ctx.filesDir, "cb6-bundle").apply { mkdirs() }
        val digest = ctx.assets.open("cb6/version.txt").bufferedReader().use { it.readText().trim() }
        check(digest.matches(Regex("[0-9a-f]{64}")))
        val dest = File(base, digest)
        if (!dest.isDirectory) {
            val temp = File(base, "installing")
            if (temp.exists()) check(temp.deleteRecursively())
            check(temp.mkdirs())
            val prefix = temp.canonicalPath + File.separator
            ZipInputStream(ctx.assets.open("cb6/runtime.zip").buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val file = File(temp, entry.name)
                    check(file.canonicalPath.startsWith(prefix))
                    if (entry.isDirectory) file.mkdirs() else {
                        file.parentFile?.mkdirs()
                        file.outputStream().use { zip.copyTo(it, 65536) }
                    }
                    zip.closeEntry()
                }
            }
            for (rel in listOf("host/shadps4-arm64-fex", "host/libc.so.6", "host/lib/libvulkan_vortek.so")) {
                check(File(temp, rel).length() > 0) { "CB6 bundle missing $rel" }
            }
            check(temp.renameTo(dest))
            base.listFiles()?.filter { it != dest && it.name.matches(Regex("[0-9a-f]{64}")) }
                ?.forEach { it.deleteRecursively() }
        }
        dest
    }

    @Synchronized fun stop() {
        val s = active ?: return
        active = null
        s.report.event("CB6_END Stopped by app")
        s.close()
    }

    fun sendKey(key: org.bachatas4.xserver.xserver.XKeycode, pressed: Boolean) {
        val padKey = XKeycode.entries.firstOrNull { it.name == key.name } ?: return
        if (active != null) BachataControlServer.onKeyChange(padKey, pressed)
    }

    fun launch(ctx: Context, game: Ps4Game, swapRedBlue: Boolean, onLog: (String) -> Unit,
               onFrame: (Bitmap) -> Unit, onExit: (Int) -> Unit) {
        val s = Session(Report(ctx, game.titleId))
        synchronized(this) {
            stop()
            active = s
            s.report.save()
        }
        val log: (String) -> Unit = { line ->
            if (active === s) {
                s.report.event(line)
                onLog(line)
            }
        }
        var operation = "JNI startup"
        try {
            log("CB6_STAGE Checking Vortek and X11")
            val error = Cb6Linker.check()
            log("CB6_LINK " + error.ifEmpty { "Vortek + X11 loaded" })
            check(error.isEmpty()) { "JNI load failed. See Graphics > Copy CB6Q report" }
            operation = "Driver selection"
            val driver = GameConfigManager.getActiveTurnipFile(ctx)
            check(RuntimeEngine.getDriverMode(ctx) == "turnip" && driver != null) {
                "CB6Q needs your Turnip ZIP. Import and select it in Graphics."
            }
            log("CB6_DRIVER " + (driver.parentFile?.name ?: driver.name).replace(Regex("[^A-Za-z0-9._-]"), "_"))
            log("CB6_STAGE Preparing private core")
            val bundle = unpack(ctx)
            val home = File(ctx.filesDir, "cb6-home").apply { mkdirs() }
            val host = File(bundle, "host")
            val libs = ctx.applicationInfo.nativeLibraryDir
            val loader = File(libs, "libbachata_host_loader.so")
            check(loader.canExecute()) { "Missing CB6 loader" }
            val cfg = GameConfigManager.loadConfig(ctx, game.titleId)
            val w = cfg.windowWidth.coerceIn(320,3840)
            val h = cfg.windowHeight.coerceIn(180,2160)
            val tmp = File(home, "tmp").apply { mkdirs() }
            val cache = File(home, ".cache").apply { mkdirs() }
            File(home, "user").mkdirs()
            GameConfigManager.applyConfigToShadPs4(ctx, home, game.titleId)
            val vb = GameConfigManager.getEffectiveVblankFrequency(ctx, game.titleId)
            val mode = GameConfigManager.captainMode(ctx, game.titleId)
            log("CB6_CONFIG requested=$mode ${w}x$h VBlank=$vb readbacks=${cfg.readbacksMode} " +
                "copy=${cfg.copyGPUBuffers} Turnip via Vortek swapRB=$swapRedBlue")
            val icd = File(home, "vortek.json")
            icd.writeText(JSONObject().put("file_format_version", "1.0.0")
                .put("ICD", JSONObject().put("api_version", "1.3.0")
                .put("library_path", File(host, "lib/libvulkan_vortek.so").absolutePath)).toString())
            val socket = File(home, "vk.sock")
            val audio = File(home, "audio.sock")
            val proc = synchronized(this) {
                check(active === s) { "CB6 launch cancelled" }
                operation = "X11 startup"
                val x = EmbeddedX11Server(w,h,log)
                s.x = x
                val display = x.start()
                check(display != "127.0.0.1:0") { "X11 startup failed" }
                val renderer = VortekRendererComponent(socket, libs, driver.absolutePath, w, h,
                    RuntimeEngine.getVortekMemoryMb(ctx), log) { bitmap ->
                    if (active === s) {
                        s.report.frame()
                        onFrame(bitmap)
                    } else bitmap.recycle()
                }
                s.renderer = renderer
                operation = "Vortek initVulkanWrapper"
                log("CB6_STAGE Initializing Vortek")
                renderer.start()
                operation = "Audio and input"
                val sound = BachataAudioServer(audio)
                s.audio = sound
                sound.start(log)
                val ctrl = BachataControlServer.start(home,log).first
                check(File(ctrl).exists()) { "Input socket failed" }
                val pb = ProcessBuilder(loader.absolutePath, "--library-path",
                    host.absolutePath + ":" + File(host,"lib").absolutePath,
                    File(host,"shadps4-arm64-fex").absolutePath,
                    "--bachata-storage-root", home.absolutePath, "--bachata-socket", ctrl,
                    "--game", game.ebootFile.absolutePath)
                    .directory(home).redirectErrorStream(true)
                pb.environment().apply {
                    remove("CB6_IMAGE_TRACE")
                    remove("CB6_CAPTAIN_MIPS")
                    if (s.report.watchEarlyExit) {
                        put("CB6_IMAGE_TRACE", "1")
                        put("CB6_CAPTAIN_MIPS", "1")
                    }
                    remove("LD_PRELOAD")
                    remove("LD_LIBRARY_PATH")
                    put("HOME",home.absolutePath)
                    put("TMPDIR",tmp.absolutePath)
                    put("XDG_RUNTIME_DIR",tmp.absolutePath)
                    put("XDG_CACHE_HOME",cache.absolutePath)
                    put("XDG_CONFIG_HOME",File(home, ".config").absolutePath)
                    put("XDG_DATA_HOME",File(home, ".local/share").absolutePath)
                    put("XKB_CONFIG_ROOT",File(bundle, "usr/share/X11/xkb").absolutePath)
                    put("GLIBC_TUNABLES","glibc.pthread.rseq=0")
                    put("DISPLAY",display)
                    put("SDL_VIDEODRIVER","x11")
                    put("SDL_VIDEO_DRIVER","x11")
                    put("XDG_SESSION_TYPE","x11")
                    put("BACHATA_ALSA_SOCKET",audio.absolutePath)
                    put("BACHATA_VORTEK_SOCKET",socket.absolutePath)
                    put("BACHATA_VORTEK_HANDSHAKE","1")
                    put("VK_ICD_FILENAMES",icd.absolutePath)
                    put("VK_DRIVER_FILES",icd.absolutePath)
                }
                log("CB6_STAGE Launching ${w}x$h Turnip")
                operation = "Core startup"
                pb.start().also { s.proc = it }
            }
            Thread({
                val code = try {
                    proc.inputStream.bufferedReader().useLines { lines -> lines.forEach(log) }
                    proc.waitFor()
                } catch (_: Exception) { -3 }
                synchronized(this) {
                    if (active === s) {
                        log("CB6_END Core exited $code")
                        active = null
                        s.close()
                        onExit(code)
                    }
                }
            }, "CB6-output").start()
        } catch (t: Throwable) {
            synchronized(this) {
                if (active === s) {
                    if (t is LinkageError) log("CB6_LINK " + Cb6Linker.describe(operation, t))
                    val reason = if (t is IllegalStateException) t.message else t.javaClass.simpleName
                    log("CB6_STAGE Startup failed $reason")
                    active = null
                    s.close()
                }
            }
            throw t
        }
    }
}
