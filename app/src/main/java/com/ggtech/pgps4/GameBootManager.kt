package com.ggtech.pgps4

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.view.Surface
import org.bachatas4.xserver.xserver.XKeycode
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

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

    private val bridgeLogs = CopyOnWriteArrayList<String>()
    private val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun bindContext(context: Context) {
        appContext = context.applicationContext
    }

    private fun appendBridgeLog(line: String) {
        bridgeLogs.add(line)
        while (bridgeLogs.size > 250) {
            bridgeLogs.removeAt(0)
        }
    }

    fun getBridgeLogText(): String = bridgeLogs.joinToString("\n")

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
        bridgeLogs.clear()
        lastPressedButtons = emptySet()

        try {
            NativeRuntimeBridge.startGameSession(ebootPath, sessionDir.absolutePath, surface)
        } catch (_: Exception) {}

        val ps4Game = Ps4Game(
            titleId = safeId,
            title = title,
            gameDir = gameDir,
            ebootFile = ebootFile,
            appVer = ""
        )

        fexOutputNote = "Vortek + ARM64 FEX: Booting $safeId..."
        appendBridgeLog("[PGPS4] Starting Vortek + X11 + ARM64-FEX for $title ($safeId)")

        RuntimeEngine.launchGame(
            context = ctx,
            game = ps4Game,
            onLog = { line ->
                appendBridgeLog(line)
                if (line.contains("Vortek") || line.contains("Seccomp") || line.contains("Booting") || line.contains("exited")) {
                    fexOutputNote = line.take(72)
                }
            },
            onFrameReady = { bmp ->
                drawBitmapToSurface(bmp)
            },
            onExit = { code ->
                fexOutputNote = "shadPS4 exited (code=$code)"
                appendBridgeLog("[PGPS4] Game process exited with code $code")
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
        val surf = activeSurface ?: return
        if (!surf.isValid || bitmap.isRecycled) return
        try {
            val canvas = surf.lockCanvas(null) ?: return
            try {
                val dst = Rect(0, 0, canvas.width, canvas.height)
                canvas.drawBitmap(bitmap, null, dst, framePaint)
            } finally {
                surf.unlockCanvasAndPost(canvas)
            }
        } catch (_: Exception) {}
    }

    fun stopSession(): String {
        activeSurface = null
        lastPressedButtons = emptySet()
        RuntimeEngine.stopGame()
        fexOutputNote = "Vortek + ARM64 FEX: Stopped"
        return try {
            NativeRuntimeBridge.stopGameSession()
        } catch (_: Exception) {
            "Stopped"
        }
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
