package com.ggtech.pgps4

import android.os.ParcelFileDescriptor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import com.bachatas4.android.runtime.pkg.PkgExtractor
import com.bachatas4.android.runtime.pkg.PkgProgressListener
import com.bachatas4.android.runtime.pkg.PkgStatus

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File

class MainActivity : ComponentActivity() {

    private var hasPermissionState = mutableStateOf(false)
    private var autoRequestedOnce = false
    private var activeTabState = mutableStateOf("games")
    private var pkgItemsState = mutableStateOf<List<PkgInfo>>(emptyList())
    private var selectedPkgState = mutableStateOf<PkgInfo?>(null)
    private var unpackedGamesState = mutableStateOf<List<Ps4BinaryInfo>>(emptyList())
    private var inspectedBinState = mutableStateOf<Ps4BinaryInfo?>(null)
    private var pkgInstallActiveState = mutableStateOf(false)
    private var pkgInstallProgressState = mutableStateOf(0f)
    private var pkgInstallStatusState = mutableStateOf("")
    private var matchedNidsState = mutableStateOf<List<OrbisNidEntry>>(emptyList())
    private var elfLoaderResultState = mutableStateOf("Not tested yet")
    private var vfsState = mutableStateOf<Ps4VfsState?>(null)
    private var selectedFolderLabelState = mutableStateOf("Default: /sdcard/PGPS4/pkg")
    private var runtimeState = mutableStateOf<FexRuntimeState?>(null)
    private var nativeInfoState = mutableStateOf("Native:Pending")
    private var jitCpuInfoState = mutableStateOf("JIT/CPU:Pending")
    private var guestVaInfoState = mutableStateOf("GuestVA:Pending")
    private var fastmemResultState = mutableStateOf("FastmemTrap:Not run yet")
    private var hleKernelResultState = mutableStateOf("HLE-Kernel:Not run yet")
    private var gnmPm4ResultState = mutableStateOf("GNM-PM4:Not run yet")
    private var gcnDecoderResultState = mutableStateOf("GCN-ISA:Not run yet")
    private var vkTriangleResultState = mutableStateOf("VkGfxPipeline:Not run yet")
    private var vulkanInfoState = mutableStateOf("Vulkan:Pending")
    private var vulkanPs4CompatState = mutableStateOf("PS4-Vulkan:Pending")
    private var spirvComputeResultState = mutableStateOf("SPIRV-Compute:Not run yet")
    private var vulkanLoopRunningState = mutableStateOf(false)
    private var vulkanLoopStatsState = mutableStateOf("Loop:Idle")
    private var vramBenchResultState = mutableStateOf("VRAM Bench:Not run yet")
    private var audioInfoState = mutableStateOf("AAudio:Pending")
    private var preflightReportTextState = mutableStateOf("Tap 'Preflight Report' to run & export checklist.")
    private var controllerState = mutableStateOf(DualShockState())
    private var nativePadPacketState = mutableStateOf("NativePad:Idle")
    private var selectedTreeUri: Uri? = null

    // Full-screen GamePlay session states
    private var playingBinState = mutableStateOf<Ps4BinaryInfo?>(null)
    private var gameSessionStatusState = mutableStateOf("Initializing...")
    private var gameSessionLogState = mutableStateOf("Boot log pending...")
    private var fexBridgeNoteState = mutableStateOf("FEX CPU Bridge: Idle")
    private var touchOverlayMask = 0

    @Volatile
    private var activeRenderSurface: Surface? = null

    @Volatile
    private var activeGameSurface: Surface? = null

    @Volatile
    private var gameSessionActive = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val statsPollRunnable = object : Runnable {
        override fun run() {
            if (vulkanLoopRunningState.value) {
                vulkanLoopStatsState.value = NativeRuntimeBridge.getVulkanLoopStats()
                mainHandler.postDelayed(this, 450L)
            }
        }
    }

    private val sessionPollRunnable = object : Runnable {
        override fun run() {
            if (playingBinState.value != null) {
                gameSessionStatusState.value = NativeRuntimeBridge.getGameSessionStatus()
                gameSessionLogState.value = GameBootManager.getBridgeLogText()
                fexBridgeNoteState.value = GameBootManager.getFexBridgeNote()
                mainHandler.postDelayed(this, 400L)
            }
        }
    }

    private val pkgPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            importPkgFile(uri)
        }
    }

    val inbuiltRefreshTick = mutableStateOf(0)

    private val turnipPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            Thread {
                val rawName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
                } ?: "Custom_Turnip.zip"
                val res = try {
                    contentResolver.openInputStream(uri)?.use { input ->
                        GameConfigManager.importTurnipZipToPool(applicationContext, input, rawName)
                    } ?: Result.failure(IllegalStateException("Cannot open Turnip ZIP"))
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    res.fold(
                        onSuccess = { entry ->
                            GameConfigManager.setActiveTurnipDriver(applicationContext, entry)
                            inbuiltRefreshTick.value++
                            Toast.makeText(this, "Turnip active: ${entry.displayName}", Toast.LENGTH_LONG).show()
                        },
                        onFailure = { err ->
                            Toast.makeText(this, "Turnip import failed: ${err.message}", Toast.LENGTH_LONG).show()
                        }
                    )
                }
            }.start()
        }
    }

    private val runtimeZipPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            Toast.makeText(this, "Extracting runtime.zip...", Toast.LENGTH_SHORT).show()
            Thread {
                val res = try {
                    contentResolver.openInputStream(uri)?.use { input ->
                        RuntimeEngine.installRuntimeFromStream(applicationContext, input) {}
                    } ?: Result.failure(IllegalStateException("Cannot open runtime.zip"))
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    inbuiltRefreshTick.value++
                    res.fold(
                        onSuccess = { Toast.makeText(this, "Runtime imported successfully", Toast.LENGTH_LONG).show() },
                        onFailure = { err -> Toast.makeText(this, "Runtime import failed: ${err.message}", Toast.LENGTH_LONG).show() }
                    )
                }
            }.start()
        }
    }


    private val updatePatchZipPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            Thread {
                val rawName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
                } ?: "CUSA01715-patch.zip"
                val res = try {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?.let { bytes -> XmlPatchManager.installGameUpdateZip(applicationContext, bytes, rawName) }
                        ?: Result.failure(IllegalStateException("Cannot open update zip"))
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    inbuiltRefreshTick.value++
                    res.fold(
                        onSuccess = { msg -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show() },
                        onFailure = { err -> Toast.makeText(this, "Update patch failed: ${err.message}", Toast.LENGTH_LONG).show() }
                    )
                }
            }.start()
        }
    }

    private val customXmlPatchPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            Thread {
                val rawName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
                } ?: "custom_patch.xml"
                val res = try {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?.let { bytes -> XmlPatchManager.importCustomXml(applicationContext, bytes, rawName) }
                        ?: Result.failure(IllegalStateException("Cannot open XML patch"))
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    inbuiltRefreshTick.value++
                    res.fold(
                        onSuccess = { list -> Toast.makeText(this, "Loaded ${list.size} XML patches ($rawName)", Toast.LENGTH_LONG).show() },
                        onFailure = { err -> Toast.makeText(this, "XML patch failed: ${err.message}", Toast.LENGTH_LONG).show() }
                    )
                }
            }.start()
        }
    }

    fun launchUpdatePatchZipPicker() {
        updatePatchZipPickerLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
    }

    fun launchCustomXmlPatchPicker() {
        customXmlPatchPickerLauncher.launch(arrayOf("text/xml", "application/xml", "application/octet-stream", "*/*"))
    }

    fun launchTurnipDriverPicker() {
        turnipPickerLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
    }

    fun launchRuntimeZipPicker() {
        runtimeZipPickerLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
    }

    fun launchSprxModulePicker() {
        sprxPickerLauncher.launch(arrayOf("*/*"))
    }

    private val sprxPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null && hasStoragePermission()) {
            Thread {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                val res = Ps4VfsManager.importSprxModule(contentResolver, uri, rootDir)
                val updatedVfs = Ps4VfsManager.ensureAndInspect(rootDir)
                runOnUiThread {
                    vfsState.value = updatedVfs
                    res.fold(
                        onSuccess = { f -> Toast.makeText(this, "Imported SPRX: ${f.name}", Toast.LENGTH_SHORT).show() },
                        onFailure = { err -> Toast.makeText(this, "SPRX import failed: ${err.message}", Toast.LENGTH_LONG).show() }
                    )
                }
            }.start()
        }
    }

    private val binaryInspectorLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            Thread {
                val info = Ps4ElfInspector.inspectUri(contentResolver, uri)
                runOnUiThread {
                    inspectedBinState.value = info
                    matchedNidsState.value = emptyList()
                    elfLoaderResultState.value = "Inspect URI mode (use Folder to play local eboot.bin)"
                    Toast.makeText(this, "${info.format}: ${info.elfMachine}/${info.elfType} (${info.segments.size} segs)", Toast.LENGTH_SHORT).show()
                }
            }.start()
        }
    }

    private val gameFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri: Uri? ->
        if (treeUri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {}
            selectedTreeUri = treeUri
            val label = resolveTreeUriToFile(treeUri)?.absolutePath ?: (treeUri.lastPathSegment ?: "Selected Game Folder")
            selectedFolderLabelState.value = label
            getSharedPreferences("pgps4_prefs", Context.MODE_PRIVATE).edit()
                .putString("selected_tree_uri", treeUri.toString())
                .putString("selected_folder_label", label)
                .apply()
            scanAndRefreshPkgs()
        }
    }

    private val fexBinPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null && hasStoragePermission()) {
            Thread {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                val res = FexRuntimeManager.installFexBinary(contentResolver, uri, rootDir)
                runOnUiThread {
                    runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                    res.fold(
                        onSuccess = { Toast.makeText(this, "Installed FEXLoader binary", Toast.LENGTH_SHORT).show() },
                        onFailure = { err -> Toast.makeText(this, "FEXLoader failed: ${err.message}", Toast.LENGTH_LONG).show() }
                    )
                }
            }.start()
        }
    }

    private val rootfsFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri: Uri? ->
        if (treeUri != null && hasStoragePermission()) {
            Thread {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                val res = FexRuntimeManager.copyTreeToRootfs(contentResolver, treeUri, rootDir)
                runOnUiThread {
                    runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                    res.fold(
                        onSuccess = { count -> Toast.makeText(this, "Copied $count RootFS files", Toast.LENGTH_SHORT).show() },
                        onFailure = { err -> Toast.makeText(this, "RootFS copy failed: ${err.message}", Toast.LENGTH_LONG).show() }
                    )
                }
            }.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prevCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val dir = java.io.File("/storage/emulated/0/PGPS4").apply { mkdirs() }
                java.io.File(dir, "last_crash.txt").writeText(
                    "Thread: ${thread.name}\n" + android.util.Log.getStackTraceString(throwable)
                )
            } catch (_: Throwable) {}
            prevCrashHandler?.uncaughtException(thread, throwable)
        }
        GameBootManager.bindContext(applicationContext)
        val prefs = getSharedPreferences("pgps4_prefs", Context.MODE_PRIVATE)
        prefs.getString("selected_tree_uri", null)?.let { saved ->
            try { selectedTreeUri = Uri.parse(saved) } catch (_: Exception) {}
        }
        prefs.getString("selected_folder_label", null)?.let { savedLabel ->
            selectedFolderLabelState.value = savedLabel
        }

        refreshHardwareInfo()
        refreshPermissionAndFiles()
        if (!hasPermissionState.value && !autoRequestedOnce) {
            autoRequestedOnce = true
            requestStoragePermission()
        }

        setContent {
            MaterialTheme {
                val playingBin = playingBinState.value
                if (!hasPermissionState.value) {
                    StoragePermissionGateScreen(
                        onGrantClick = { requestStoragePermission() },
                        onRecheckClick = { refreshPermissionAndFiles() }
                    )
                } else if (playingBin != null) {
                    GamePlayScreen(
                        gameTitle = playingBin.sfoTitle ?: playingBin.sfoTitleId ?: playingBin.name,
                        sessionStatus = gameSessionStatusState.value,
                        fexBridgeNote = fexBridgeNoteState.value,
                        sessionLog = gameSessionLogState.value,
                        onSurfaceReady = { surf ->
                            activeGameSurface = surf
                            launchGameOnSurface(playingBin, surf)
                        },
                        onSurfaceDestroyed = {
                            activeGameSurface = null
                            stopGameSurfaceOnly()
                        },
                        onTouchMaskChange = { maskBit, held -> updateTouchOverlayMask(maskBit, held) },
                        onExitClick = { exitGameSession() },
                        titleId = playingBin.sfoTitleId ?: "global"
                    )
                } else {
                    Pgps4HomeScreen(
                        activeSection = activeTabState.value,
                        onChangeSection = { tab ->
                            if (tab != "gpu" && vulkanLoopRunningState.value) stopVulkanRenderLoop()
                            activeTabState.value = tab
                        },
                        folderLabel = selectedFolderLabelState.value,
                        runtimeState = runtimeState.value,
                        vfsState = vfsState.value,
                        nativeInfo = nativeInfoState.value,
                        jitCpuInfo = jitCpuInfoState.value,
                        guestVaInfo = guestVaInfoState.value,
                        fastmemResult = fastmemResultState.value,
                        hleKernelResult = hleKernelResultState.value,
                        gnmPm4Result = gnmPm4ResultState.value,
                        gcnDecoderResult = gcnDecoderResultState.value,
                        vkTriangleResult = vkTriangleResultState.value,
                        vulkanInfo = vulkanInfoState.value,
                        vulkanPs4Compat = vulkanPs4CompatState.value,
                        spirvComputeResult = spirvComputeResultState.value,
                        vulkanLoopRunning = vulkanLoopRunningState.value,
                        vulkanLoopStats = vulkanLoopStatsState.value,
                        vramBenchResult = vramBenchResultState.value,
                        audioInfo = audioInfoState.value,
                        preflightReportText = preflightReportTextState.value,
                        onSurfaceChanged = { surf ->
                            if (surf == null && vulkanLoopRunningState.value) stopVulkanRenderLoop()
                            activeRenderSurface = surf
                        },
                        onToggleVulkanLoop = {
                            if (vulkanLoopRunningState.value) stopVulkanRenderLoop() else startVulkanRenderLoop()
                        },
                        onRunVkTriangle = { runVulkanTriangleTest() },
                        onRunGcnDecoder = { runGcnShaderDecoderTest() },
                        onRunSpirvCompute = { runSpirvComputePipelineTest() },
                        onRunFastmemTrap = { runFastmemTrapTest() },
                        onRunHleKernelTest = { runHleKernelTest() },
                        onRunGnmPm4Test = { runGnmPm4Test() },
                        onRunVramBench = { runVramBandwidthBench() },
                        onPlayAudioTone = { runAudioToneTest() },
                        controllerState = controllerState.value,
                        nativePadPacket = nativePadPacketState.value,
                        onVirtualPadButton = { btn ->
                            syncControllerToNative(DualShockInputMapper.toggleVirtualButton(controllerState.value, btn))
                        },
                        onClearPadButtons = {
                            touchOverlayMask = 0
                            syncControllerToNative(DualShockInputMapper.clearVirtualButtons(controllerState.value))
                        },
                        pkgItems = pkgItemsState.value,
                        selectedPkg = selectedPkgState.value,
                        unpackedGames = unpackedGamesState.value,
                        inspectedBin = inspectedBinState.value,
                        matchedNids = matchedNidsState.value,
                        elfLoaderResult = elfLoaderResultState.value,
                        onSelectPkg = { pkg -> selectedPkgState.value = pkg },
                        onSelectBin = { bin ->
                            inspectedBinState.value = bin
                            elfLoaderResultState.value = "Ready to Play or Load FSELF"
                            scanSelectedBinaryNids(bin)
                        },
                        onPlaySelectedGame = { enterGamePlayMode() },
                        onRunGuestLoaderDryRun = { runGuestElfDryRun() },
                        onPickElfClick = { binaryInspectorLauncher.launch(arrayOf("*/*")) },
                        onImportSprxClick = { sprxPickerLauncher.launch(arrayOf("*/*")) },
                        pkgInstallActive = pkgInstallActiveState.value,
                        pkgInstallProgress = pkgInstallProgressState.value,
                        pkgInstallStatus = pkgInstallStatusState.value,
                        onInstallPkg = { installSelectedPkg() },
                        onCancelPkgInstall = { cancelPkgInstall() },
                        onExtractPkgMeta = { extractSelectedPkgMetadata() },
                        onDeleteSelectedPkg = { deleteSelectedPkgFile() },
                        onImportPkgClick = { pkgPickerLauncher.launch(arrayOf("*/*")) },
                        onSelectFolderClick = { gameFolderLauncher.launch(null) },
                        onPickFexBinClick = { fexBinPickerLauncher.launch(arrayOf("*/*")) },
                        onStageInternalClick = { stageFexInternal() },
                        onPickRootfsClick = { rootfsFolderLauncher.launch(null) },
                        onClearRootfsClick = { clearRootfsFolder() },
                        onSyncConfigClick = { syncFexConfig() },
                        onUpdateFexConfig = { t, tso, mb -> updateFexConfigOptions(t, tso, mb) },
                        onProbeFexClick = { flag, extra, internal -> runFexDiagnosticProbe(flag, extra, internal) },
                        onExportPreflightClick = { exportPreflightReport() },
                        onSnapshotClick = { writeDiagnosticSnapshot() },
                        onClearLogsClick = { clearProbeLogs() },
                        onRefreshGamepads = { refreshGamepads() },
                        onRefreshAll = {
                            refreshHardwareInfo()
                            scanAndRefreshPkgs()
                        }
                    )
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && playingBinState.value != null) {
            applySystemBars(hide = true)
        }
    }

    override fun onResume() {
        super.onResume()
        val bin = playingBinState.value
        if (bin != null) {
            applySystemBars(hide = true)
            val surf = activeGameSurface
            if (!gameSessionActive && surf != null && surf.isValid) {
                launchGameOnSurface(bin, surf)
            }
        } else {
            refreshHardwareInfo()
            refreshPermissionAndFiles()
        }
    }

    override fun onPause() {
        stopVulkanRenderLoop()
        if (playingBinState.value != null) {
            stopGameSurfaceOnly()
        }
        super.onPause()
    }

    override fun onDestroy() {
        stopVulkanRenderLoop()
        mainHandler.removeCallbacks(sessionPollRunnable)
        gameSessionActive = false
        GameBootManager.stopSession()
        super.onDestroy()
    }

    private fun applySystemBars(hide: Boolean) {
        try {
            WindowCompat.setDecorFitsSystemWindows(window, !hide)
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            if (hide) {
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        } catch (_: Exception) {
        }
    }

    private fun setImmersiveGameplayMode(enabled: Boolean) {
        applySystemBars(hide = enabled)
        requestedOrientation = if (enabled) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun enterGamePlayMode() {
        val bin = inspectedBinState.value
        if (bin == null || bin.filePath == null) {
            Toast.makeText(this, "Pehle Folder se koi unpacked PS4 game (eboot.bin) select karo", Toast.LENGTH_LONG).show()
            return
        }
        stopVulkanRenderLoop()
        touchOverlayMask = 0
        gameSessionStatusState.value = "Loading FSELF & Linking Orbis HLE..."
        gameSessionLogState.value = GameBootManager.getBridgeLogText()
        fexBridgeNoteState.value = "FEX CPU Bridge: Checking..."
        setImmersiveGameplayMode(true)
        playingBinState.value = bin
    }

    private fun launchGameOnSurface(bin: Ps4BinaryInfo, surface: Surface) {
        GameBootManager.bindContext(applicationContext)
        if (!surface.isValid) return
        synchronized(this) {
            if (gameSessionActive) return
            gameSessionActive = true
        }
        Thread {
            val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
            val res = GameBootManager.startSession(bin, rootDir, filesDir, surface)
            runOnUiThread {
                if (playingBinState.value == null) {
                    gameSessionActive = false
                    GameBootManager.stopSession()
                    return@runOnUiThread
                }
                res.fold(
                    onSuccess = { info ->
                        gameSessionStatusState.value = info.bootSummary
                        fexBridgeNoteState.value = info.fexBridgeNote
                        gameSessionLogState.value = GameBootManager.getBridgeLogText()
                        mainHandler.removeCallbacks(sessionPollRunnable)
                        mainHandler.postDelayed(sessionPollRunnable, 350L)
                    },
                    onFailure = { err ->
                        gameSessionActive = false
                        gameSessionStatusState.value = "Boot Failed: ${err.message}"
                        gameSessionLogState.value = GameBootManager.getBridgeLogText()
                        Toast.makeText(this, "Boot failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                )
            }
        }.start()
    }

    private fun stopGameSurfaceOnly() {
        mainHandler.removeCallbacks(sessionPollRunnable)
        gameSessionActive = false
        GameBootManager.stopSession()
    }

    private fun exitGameSession() {
        mainHandler.removeCallbacks(sessionPollRunnable)
        touchOverlayMask = 0
        gameSessionActive = false
        activeGameSurface = null
        GameBootManager.stopSession()
        playingBinState.value = null
        setImmersiveGameplayMode(false)
        syncControllerToNative(controllerState.value)
    }

    private fun updateTouchOverlayMask(maskBit: Int, held: Boolean) {
        touchOverlayMask = if (held) {
            touchOverlayMask or maskBit
        } else {
            touchOverlayMask and maskBit.inv()
        }
        syncControllerToNative(controllerState.value)
    }

    private fun resolveTreeUriToFile(treeUri: Uri?): File? {
        if (treeUri == null) return null
        return try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val colonIdx = docId.indexOf(':')
            if (colonIdx < 0) return null
            val volume = docId.substring(0, colonIdx)
            val relPath = docId.substring(colonIdx + 1).trimStart('/')
            val candidate = if (volume.equals("primary", ignoreCase = true)) {
                if (relPath.isEmpty()) Environment.getExternalStorageDirectory()
                else File(Environment.getExternalStorageDirectory(), relPath)
            } else {
                if (relPath.isEmpty()) File("/storage/$volume")
                else File("/storage/$volume/$relPath")
            }
            if (candidate.exists() && candidate.isDirectory) candidate else null
        } catch (_: Exception) {
            null
        }
    }

    private fun syncControllerToNative(state: DualShockState) {
        controllerState.value = state
        val hwMask = state.pressedButtons.fold(0) { acc, b -> acc or DualShockInputMapper.orbisMaskForButton(b) }
        val combinedMask = hwMask or touchOverlayMask
        val lxB = ((state.lx * 127f) + 128f).toInt().coerceIn(0, 255)
        val lyB = ((state.ly * 127f) + 128f).toInt().coerceIn(0, 255)
        val rxB = ((state.rx * 127f) + 128f).toInt().coerceIn(0, 255)
        val ryB = ((state.ry * 127f) + 128f).toInt().coerceIn(0, 255)
        val l2B = maxOf((state.l2 * 255f).toInt().coerceIn(0, 255), if ((touchOverlayMask and OrbisTouchMasks.L2) != 0) 255 else 0)
        val r2B = maxOf((state.r2 * 255f).toInt().coerceIn(0, 255), if ((touchOverlayMask and OrbisTouchMasks.R2) != 0) 255 else 0)
        NativeRuntimeBridge.updatePadState(combinedMask, lxB, lyB, rxB, ryB, l2B, r2B)
        NativeRuntimeBridge.pushSessionPad(combinedMask, lxB, lyB, rxB, ryB, l2B, r2B)
        nativePadPacketState.value = NativeRuntimeBridge.readPadState()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (playingBinState.value != null && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) exitGameSession()
            return true
        }
        val updated = DualShockInputMapper.applyKeyEvent(controllerState.value, event)
        if (updated != null) {
            syncControllerToNative(updated)
            if ((activeTabState.value == "pad" || playingBinState.value != null) && event.keyCode != KeyEvent.KEYCODE_BACK) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val updated = DualShockInputMapper.applyMotionEvent(controllerState.value, ev)
        if (updated != null) {
            syncControllerToNative(updated)
            if (activeTabState.value == "pad" || playingBinState.value != null) return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) refreshPermissionAndFiles()
    }

    private fun scanSelectedBinaryNids(bin: Ps4BinaryInfo) {
        val path = bin.filePath ?: run {
            matchedNidsState.value = emptyList()
            return
        }
        Thread {
            val matches = Ps4NidResolver.scanFileForKnownNids(File(path))
            runOnUiThread {
                if (inspectedBinState.value?.filePath == path) matchedNidsState.value = matches
            }
        }.start()
    }

    private fun runVulkanTriangleTest() {
        val surf = activeRenderSurface
        if (surf == null || !surf.isValid) {
            Toast.makeText(this, "Surface ready nahi hai", Toast.LENGTH_SHORT).show()
            return
        }
        if (vulkanLoopRunningState.value) stopVulkanRenderLoop()
        vkTriangleResultState.value = "Building SPIR-V VkGraphicsPipeline..."
        Thread {
            val res = NativeRuntimeBridge.runVulkanGraphicsTriangleTest(surf)
            runOnUiThread {
                vkTriangleResultState.value = res
                Toast.makeText(this, res.take(90), Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun runGcnShaderDecoderTest() {
        gcnDecoderResultState.value = "Decoding AMD GCN (PS4 GFX7) microcode..."
        Thread {
            val res = NativeRuntimeBridge.runGcnShaderDecoderTest()
            runOnUiThread {
                gcnDecoderResultState.value = res
                Toast.makeText(this, res.take(90), Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun runSpirvComputePipelineTest() {
        spirvComputeResultState.value = "Dispatching SPIR-V 1.0 compute shader..."
        Thread {
            val res = NativeRuntimeBridge.runVulkanComputeTest()
            runOnUiThread {
                spirvComputeResultState.value = res
                Toast.makeText(this, res.take(90), Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun runFastmemTrapTest() {
        fastmemResultState.value = "Testing PROT_NONE -> SIGSEGV -> mprotect..."
        Thread {
            val res = NativeRuntimeBridge.testFastmemTrap()
            runOnUiThread {
                fastmemResultState.value = res
                Toast.makeText(this, res.take(90), Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun runHleKernelTest() {
        hleKernelResultState.value = "Running DirectMem16M + Usleep + Pthread test..."
        Thread {
            val res = NativeRuntimeBridge.runHleKernelTest()
            runOnUiThread {
                hleKernelResultState.value = res
                Toast.makeText(this, res.take(90), Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun runGnmPm4Test() {
        gnmPm4ResultState.value = "Decoding AMD GCN / PS4 GNM PM4 Type-3 stream..."
        Thread {
            val res = NativeRuntimeBridge.runGnmPm4DecoderTest()
            runOnUiThread {
                gnmPm4ResultState.value = res
                Toast.makeText(this, res.take(90), Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun exportPreflightReport() {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            try {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                val stateNow = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                val vfsNow = Ps4VfsManager.ensureAndInspect(rootDir)
                val sysNow = NativeRuntimeBridge.inspectSystem()
                val jitNow = NativeRuntimeBridge.inspectJitAndCpu()
                val vaNow = NativeRuntimeBridge.testGuestAddressSpace()
                val vkNow = NativeRuntimeBridge.inspectVulkan()
                val ps4VkNow = NativeRuntimeBridge.inspectVulkanPs4Compat()
                val audioNow = NativeRuntimeBridge.testAudioOut(playTone = false)
                val spirvNow = if (spirvComputeResultState.value.startsWith("SPIRV-Compute:OK")) spirvComputeResultState.value else NativeRuntimeBridge.runVulkanComputeTest()
                val trapNow = if (fastmemResultState.value.startsWith("FastmemTrap:OK")) fastmemResultState.value else NativeRuntimeBridge.testFastmemTrap()
                val hleNow = if (hleKernelResultState.value.startsWith("HLE-Kernel:OK")) hleKernelResultState.value else NativeRuntimeBridge.runHleKernelTest()
                val pm4Now = if (gnmPm4ResultState.value.startsWith("GNM-PM4:OK")) gnmPm4ResultState.value else NativeRuntimeBridge.runGnmPm4DecoderTest()
                val gcnNow = if (gcnDecoderResultState.value.startsWith("GCN-ISA:OK")) gcnDecoderResultState.value else NativeRuntimeBridge.runGcnShaderDecoderTest()
                val pads = DualShockInputMapper.inspectConnectedGamepads()
                val report = Ps4LaunchPreflight.buildReport(
                    stateNow, vfsNow, sysNow,
                    "$jitNow | $hleNow",
                    vaNow, trapNow, vkNow,
                    "$ps4VkNow | $pm4Now | $gcnNow | ${vkTriangleResultState.value}",
                    spirvNow, vramBenchResultState.value, audioNow, pads.size,
                    selectedPkgState.value, inspectedBinState.value
                )
                val outFile = Ps4LaunchPreflight.writeReportFile(rootDir, report)
                runOnUiThread {
                    runtimeState.value = stateNow
                    vfsState.value = vfsNow
                    nativeInfoState.value = sysNow
                    jitCpuInfoState.value = jitNow
                    guestVaInfoState.value = vaNow
                    vulkanInfoState.value = vkNow
                    vulkanPs4CompatState.value = ps4VkNow
                    audioInfoState.value = audioNow
                    spirvComputeResultState.value = spirvNow
                    fastmemResultState.value = trapNow
                    hleKernelResultState.value = hleNow
                    gnmPm4ResultState.value = pm4Now
                    gcnDecoderResultState.value = gcnNow
                    preflightReportTextState.value = report.reportText
                    Toast.makeText(this, "Preflight ${report.passedCount}/${report.totalCount} saved: ${outFile.name}", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Preflight failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun runGuestElfDryRun() {
        val path = inspectedBinState.value?.filePath ?: run {
            Toast.makeText(this, "Select a game eboot.bin first", Toast.LENGTH_LONG).show()
            return
        }
        elfLoaderResultState.value = "Loading FSELF PT_LOAD + DT_SCE_*..."
        Thread {
            val res = NativeRuntimeBridge.loadFselfFull(path)
            runOnUiThread {
                elfLoaderResultState.value = res
                Toast.makeText(this, res.take(90), Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun runVramBandwidthBench() {
        vramBenchResultState.value = "Running 64MB Staging -> DeviceLocal copy..."
        Thread {
            val res = NativeRuntimeBridge.runVulkanMemoryBench()
            runOnUiThread {
                vramBenchResultState.value = res
                Toast.makeText(this, res.take(90), Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun startVulkanRenderLoop() {
        val surf = activeRenderSurface
        if (surf == null || !surf.isValid) {
            Toast.makeText(this, "Surface ready nahi hai", Toast.LENGTH_SHORT).show()
            return
        }
        val res = NativeRuntimeBridge.startVulkanLoop(surf)
        vulkanLoopStatsState.value = res
        if (res == "Loop:Started") {
            vulkanLoopRunningState.value = true
            mainHandler.removeCallbacks(statsPollRunnable)
            mainHandler.postDelayed(statsPollRunnable, 350L)
        } else {
            Toast.makeText(this, res, Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopVulkanRenderLoop() {
        mainHandler.removeCallbacks(statsPollRunnable)
        if (vulkanLoopRunningState.value) {
            vulkanLoopRunningState.value = false
            vulkanLoopStatsState.value = NativeRuntimeBridge.stopVulkanLoop()
        } else {
            NativeRuntimeBridge.stopVulkanLoop()
        }
    }

    private fun runAudioToneTest() {
        Thread {
            val res = NativeRuntimeBridge.testAudioOut(playTone = true)
            runOnUiThread {
                audioInfoState.value = res
                Toast.makeText(this, res.take(90), Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun updateFexConfigOptions(threads: Int, tsoEnabled: Boolean, multiblockEnabled: Boolean) {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            try {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                FexRuntimeManager.updateConfigOptions(rootDir, threads, tsoEnabled, multiblockEnabled)
                val updated = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                runOnUiThread { runtimeState.value = updated }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Config update failed: ${e.message}", Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    private fun refreshGamepads() {
        controllerState.value = controllerState.value.copy(connectedGamepads = DualShockInputMapper.inspectConnectedGamepads())
        nativePadPacketState.value = NativeRuntimeBridge.readPadState()
    }

    private fun refreshHardwareInfo() {
        nativeInfoState.value = NativeRuntimeBridge.inspectSystem()
        jitCpuInfoState.value = NativeRuntimeBridge.inspectJitAndCpu()
        guestVaInfoState.value = NativeRuntimeBridge.testGuestAddressSpace()
        vulkanInfoState.value = NativeRuntimeBridge.inspectVulkan()
        vulkanPs4CompatState.value = NativeRuntimeBridge.inspectVulkanPs4Compat()
        audioInfoState.value = NativeRuntimeBridge.testAudioOut(playTone = false)
        refreshGamepads()
    }

    private fun cancelPkgInstall() {
        if (!pkgInstallActiveState.value) return
        pkgInstallStatusState.value = "Cancelling PKG install..."
        Thread {
            try { PkgExtractor.nativeCancel() } catch (_: Throwable) {}
        }.start()
    }

    private fun installSelectedPkg() {
        if (pkgInstallActiveState.value) {
            Toast.makeText(this, "PKG install already running", Toast.LENGTH_SHORT).show()
            return
        }
        val pkg = selectedPkgState.value
        val path = pkg?.filePath ?: run {
            Toast.makeText(this, "Select a local .pkg file first", Toast.LENGTH_LONG).show()
            return
        }
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        val loadErr = PkgExtractor.loadError
        if (loadErr != null) {
            Toast.makeText(this, "PKG engine load error: $loadErr", Toast.LENGTH_LONG).show()
            return
        }
        val pkgFile = File(path)
        if (!pkgFile.exists() || !pkgFile.isFile) {
            Toast.makeText(this, "PKG file not found on disk", Toast.LENGTH_LONG).show()
            return
        }

        pkgInstallActiveState.value = true
        pkgInstallProgressState.value = 0f
        pkgInstallStatusState.value = "Starting install: ${pkgFile.name}..."

        Thread {
            try {
                val probe = try {
                    ParcelFileDescriptor.open(pkgFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        PkgExtractor.nativeProbe(pfd.fd)
                    }
                } catch (_: Throwable) { null }

                val rawFolder = listOfNotNull(
                    probe?.titleId?.takeIf { it.isNotBlank() },
                    pkg.sfoTitleId?.takeIf { it.isNotBlank() },
                    pkg.detectedTitleId?.takeIf { it.isNotBlank() },
                    pkgFile.nameWithoutExtension
                ).first().replace(Regex("[^A-Za-z0-9._-]"), "_")

                val gamesRoot = File(Environment.getExternalStorageDirectory(), "PGPS4/games").apply { mkdirs() }
                val outDir = File(gamesRoot, rawFolder).apply { mkdirs() }

                var lastUiMs = 0L
                val listener = object : PkgProgressListener {
                    override fun onProgress(doneBytes: Long, totalBytes: Long, currentFile: String?) {
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs < 150L && doneBytes < totalBytes) return
                        lastUiMs = now
                        val frac = if (totalBytes > 0L) (doneBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                        val pct = (frac * 100f).toInt()
                        val doneMb = doneBytes / (1024L * 1024L)
                        val totMb = (totalBytes / (1024L * 1024L)).coerceAtLeast(1L)
                        val cur = currentFile?.substringAfterLast('/')?.take(28) ?: ""
                        runOnUiThread {
                            pkgInstallProgressState.value = frac
                            pkgInstallStatusState.value = "Installing $rawFolder: $pct% ($doneMb/$totMb MB) $cur"
                        }
                    }
                }

                runOnUiThread {
                    pkgInstallStatusState.value = "Unpacking $rawFolder to PGPS4/games/$rawFolder..."
                }

                var res = ParcelFileDescriptor.open(pkgFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PkgExtractor.nativeExtract(pfd.fd, outDir.absolutePath, null, listener)
                }
                if (res.status == PkgStatus.NEED_PASSCODE) {
                    runOnUiThread {
                        pkgInstallStatusState.value = "Retrying $rawFolder with fPKG default passcode..."
                    }
                    res = ParcelFileDescriptor.open(pkgFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        PkgExtractor.nativeExtract(
                            pfd.fd,
                            outDir.absolutePath,
                            "00000000000000000000000000000000",
                            listener
                        )
                    }
                }

                runOnUiThread {
                    pkgInstallActiveState.value = false
                    when (res.status) {
                        PkgStatus.OK -> {
                            pkgInstallProgressState.value = 1f
                            val candidateDirs = buildList {
                                res.outputPath?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
                                add(outDir)
                                outDir.listFiles()?.filter { it.isDirectory }?.forEach { add(it) }
                            }
                            val installedBin = candidateDirs.firstNotNullOfOrNull { dir ->
                                val eb = File(dir, "eboot.bin")
                                if (eb.exists() && eb.isFile) Ps4ElfInspector.inspectFile(eb) else null
                            }
                            scanAndRefreshPkgs()
                            if (installedBin != null) {
                                inspectedBinState.value = installedBin
                                elfLoaderResultState.value = "Installed from PKG - Ready to Play"
                                scanSelectedBinaryNids(installedBin)
                                pkgInstallStatusState.value = "Installed ${installedBin.sfoTitle ?: rawFolder}! Tap Play Game."
                                Toast.makeText(this, "Installed! Tap Play Game to launch.", Toast.LENGTH_LONG).show()
                            } else {
                                pkgInstallStatusState.value = "Extracted to PGPS4/games/$rawFolder (Refresh or inspect eboot.bin)"
                                Toast.makeText(this, "PKG extracted to PGPS4/games/$rawFolder", Toast.LENGTH_LONG).show()
                            }
                        }
                        PkgStatus.CANCELLED -> {
                            pkgInstallStatusState.value = "PKG install cancelled."
                            Toast.makeText(this, "PKG install cancelled", Toast.LENGTH_SHORT).show()
                        }
                        PkgStatus.NEED_PASSCODE -> {
                            val msg = res.errorMessage ?: "Retail encrypted PKG requires valid passcode"
                            pkgInstallStatusState.value = "Need passcode: $msg"
                            Toast.makeText(this, "Need passcode: $msg", Toast.LENGTH_LONG).show()
                        }
                        PkgStatus.ERROR -> {
                            val msg = listOfNotNull(res.errorMessage, res.outputPath).firstOrNull { it.isNotBlank() } ?: "Unknown error"
                            pkgInstallStatusState.value = "Install failed: $msg"
                            Toast.makeText(this, "PKG install failed: $msg", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    pkgInstallActiveState.value = false
                    pkgInstallStatusState.value = "Install error: ${t.message}"
                    Toast.makeText(this, "PKG install error: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun extractSelectedPkgMetadata() {
        val path = selectedPkgState.value?.filePath ?: run {
            Toast.makeText(this, "Import PKG or select local folder first to extract metadata", Toast.LENGTH_LONG).show()
            return
        }
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            val extractRoot = File(Environment.getExternalStorageDirectory(), "PGPS4/extracted")
            val res = PkgInspector.extractUnencryptedEntries(File(path), extractRoot)
            runOnUiThread {
                res.fold(
                    onSuccess = { (outDir, count) ->
                        scanAndRefreshPkgs()
                        Toast.makeText(this, "Extracted $count meta files to ${outDir.name}", Toast.LENGTH_LONG).show()
                    },
                    onFailure = { err -> Toast.makeText(this, "Extract failed: ${err.message}", Toast.LENGTH_LONG).show() }
                )
            }
        }.start()
    }

    private fun stageFexInternal() {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
            val res = FexRuntimeManager.stageFexBinaryToInternal(rootDir, filesDir)
            val updated = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
            runOnUiThread {
                runtimeState.value = updated
                res.fold(
                    onSuccess = { dst -> Toast.makeText(this, "Staged to internal: ${dst.name}", Toast.LENGTH_SHORT).show() },
                    onFailure = { err -> Toast.makeText(this, "Stage failed: ${err.message}", Toast.LENGTH_LONG).show() }
                )
            }
        }.start()
    }

    private fun clearRootfsFolder() {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            try {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                val removed = FexRuntimeManager.clearRootfsContents(rootDir)
                val updated = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                runOnUiThread {
                    runtimeState.value = updated
                    Toast.makeText(this, "Cleared $removed RootFS entries", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "RootFS clear failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun deleteSelectedPkgFile() {
        val current = selectedPkgState.value ?: return
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
            val deleted = FexRuntimeManager.deleteDefaultPkgFile(rootDir, current.name)
            runOnUiThread {
                if (deleted) {
                    if (selectedPkgState.value?.name == current.name) selectedPkgState.value = null
                    scanAndRefreshPkgs()
                    Toast.makeText(this, "Deleted: ${current.name}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Delete skipped (not in /sdcard/PGPS4/pkg)", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun writeDiagnosticSnapshot() {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            try {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                val currentState = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                val currentNative = NativeRuntimeBridge.inspectSystem()
                val currentJitCpu = NativeRuntimeBridge.inspectJitAndCpu()
                val currentGuestVa = NativeRuntimeBridge.testGuestAddressSpace()
                val currentVulkan = NativeRuntimeBridge.inspectVulkan()
                val currentPs4Vk = NativeRuntimeBridge.inspectVulkanPs4Compat()
                val currentAudio = NativeRuntimeBridge.testAudioOut(playTone = false)
                val pads = DualShockInputMapper.inspectConnectedGamepads()
                val msg = FexRuntimeManager.appendDiagnosticSnapshot(
                    rootDir, currentState, currentNative,
                    "$currentJitCpu | ${fastmemResultState.value} | ${hleKernelResultState.value}",
                    currentGuestVa, currentVulkan,
                    "$currentPs4Vk | ${spirvComputeResultState.value} | ${gnmPm4ResultState.value} | ${gcnDecoderResultState.value}",
                    "${vulkanLoopStatsState.value} | ${vkTriangleResultState.value} | ${vramBenchResultState.value}",
                    currentAudio, selectedPkgState.value, inspectedBinState.value, pads.size
                )
                val refreshed = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                runOnUiThread {
                    nativeInfoState.value = currentNative
                    jitCpuInfoState.value = currentJitCpu
                    guestVaInfoState.value = currentGuestVa
                    vulkanInfoState.value = currentVulkan
                    vulkanPs4CompatState.value = currentPs4Vk
                    audioInfoState.value = currentAudio
                    controllerState.value = controllerState.value.copy(connectedGamepads = pads)
                    runtimeState.value = refreshed
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Snapshot failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun clearProbeLogs() {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            try {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                FexRuntimeManager.clearProbeLog(rootDir)
                val updated = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                runOnUiThread {
                    runtimeState.value = updated
                    Toast.makeText(this, "Cleared probe.log & fex_stderr.log", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Clear failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun syncFexConfig() {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            try {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                val threads = FexRuntimeManager.writeSyncedConfig(rootDir)
                val updated = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                runOnUiThread {
                    runtimeState.value = updated
                    Toast.makeText(this, "Synced fex_default.json (threads=$threads)", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Config sync failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun runFexDiagnosticProbe(argFlag: String?, extraArg: String? = null, useInternal: Boolean = false) {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
            val summary = FexRuntimeManager.runFexProbe(rootDir, filesDir, argFlag, extraArg, useInternal)
            val nativeNow = NativeRuntimeBridge.inspectSystem()
            runOnUiThread {
                nativeInfoState.value = nativeNow
                runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                Toast.makeText(this, summary, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val readOk = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            val writeOk = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            readOk && writeOk
        }
    }

    private fun refreshPermissionAndFiles() {
        val granted = hasStoragePermission()
        hasPermissionState.value = granted
        if (granted) {
            val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
            runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
            vfsState.value = Ps4VfsManager.ensureAndInspect(rootDir)
            scanAndRefreshPkgs()
        } else {
            pkgItemsState.value = emptyList()
            unpackedGamesState.value = emptyList()
            selectedPkgState.value = null
            runtimeState.value = null
            vfsState.value = null
        }
    }

    private fun inspectPkgFilesInDir(dir: File?): List<PkgInfo> {
        if (dir == null || !dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".pkg", ignoreCase = true) }
            ?.map { PkgInspector.inspectFile(it) }
            ?: emptyList()
    }

    private fun inspectSelectedTreePkgFiles(treeUri: Uri?): List<PkgInfo> {
        if (treeUri == null) return emptyList()
        val found = mutableListOf<PkgInfo>()
        try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
                null, null, null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else ""
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val docChildId = if (idIdx >= 0) cursor.getString(idIdx) else null
                    if (name != null && docChildId != null && mime != DocumentsContract.Document.MIME_TYPE_DIR && name.endsWith(".pkg", true)) {
                        val itemUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docChildId)
                        found.add(PkgInspector.inspectUri(contentResolver, itemUri, "[Folder] $name"))
                    }
                }
            }
        } catch (_: Exception) {}
        return found
    }

    private fun scanAndRefreshPkgs() {
        val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
        runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
        vfsState.value = Ps4VfsManager.ensureAndInspect(rootDir)

        val selectedDir = resolveTreeUriToFile(selectedTreeUri)
        val defaultPkgs = File(rootDir, "pkg").let { d ->
            if (d.exists()) d.listFiles()?.filter { it.isFile }?.map { PkgInspector.inspectFile(it) } ?: emptyList() else emptyList()
        }
        val folderPkgs = if (selectedDir != null) inspectPkgFilesInDir(selectedDir) else inspectSelectedTreePkgFiles(selectedTreeUri)
        val combinedPkgs = (defaultPkgs + folderPkgs)
            .distinctBy { it.filePath ?: it.name }
            .sortedBy { it.name.lowercase() }
        pkgItemsState.value = combinedPkgs
        val currentPkgKey = selectedPkgState.value?.filePath ?: selectedPkgState.value?.name
        selectedPkgState.value = if (currentPkgKey != null) {
            combinedPkgs.find { (it.filePath ?: it.name) == currentPkgKey } ?: combinedPkgs.firstOrNull()
        } else {
            combinedPkgs.firstOrNull()
        }

        val defaultUnpacked = Ps4ElfInspector.scanUnpackedGames(File(rootDir, "games"))
        val folderUnpacked = if (selectedDir != null) Ps4ElfInspector.scanUnpackedGames(selectedDir) else emptyList()
        val combinedUnpacked = (defaultUnpacked + folderUnpacked)
            .distinctBy { it.filePath ?: it.name }
            .sortedBy { it.name.lowercase() }
        unpackedGamesState.value = combinedUnpacked

        val currentBinPath = inspectedBinState.value?.filePath
        val nextBin = when {
            currentBinPath != null -> combinedUnpacked.find { it.filePath == currentBinPath } ?: combinedUnpacked.firstOrNull()
            inspectedBinState.value != null -> inspectedBinState.value
            else -> combinedUnpacked.firstOrNull()
        }
        if (nextBin != null && nextBin.filePath != currentBinPath) {
            inspectedBinState.value = nextBin
            elfLoaderResultState.value = "Ready to Play or Load FSELF"
            scanSelectedBinaryNids(nextBin)
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
        } else {
            val needed = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (needed.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
                ActivityCompat.requestPermissions(this, needed, 1001)
            }
        }
    }

    private fun importPkgFile(uri: Uri) {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            try {
                val destDir = File(Environment.getExternalStorageDirectory(), "PGPS4/pkg")
                if (!destDir.exists()) destDir.mkdirs()
                val displayName = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameCol = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameCol >= 0 && cursor.moveToFirst()) cursor.getString(nameCol) else null
                } ?: "game_${System.currentTimeMillis()}.pkg"
                val cleanName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val target = File(destDir, if (cleanName.endsWith(".pkg", true)) cleanName else "$cleanName.pkg")
                contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                runOnUiThread {
                    scanAndRefreshPkgs()
                    Toast.makeText(this, "Imported: ${target.name}", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Import failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }
}

@Composable
private fun GameIconThumb(iconPath: String?) {
    if (iconPath == null) return
    val bmp = remember(iconPath) {
        try {
            val f = File(iconPath)
            if (f.exists() && f.isFile) {
                BitmapFactory.decodeFile(iconPath, BitmapFactory.Options().apply { inSampleSize = 2 })?.asImageBitmap()
            } else null
        } catch (_: Throwable) {
            null
        }
    }
    if (bmp != null) {
        Image(bitmap = bmp, contentDescription = "Game Icon", modifier = Modifier.size(56.dp))
    }
}

private fun findExtractedIconPath(pkg: PkgInfo?): String? {
    if (pkg == null) return null
    val baseName = pkg.name.removePrefix("[Folder] ").substringBeforeLast('.')
    val folderKey = (pkg.detectedTitleId ?: baseName).replace(Regex("[^A-Za-z0-9._-]"), "_")
    val iconFile = File(Environment.getExternalStorageDirectory(), "PGPS4/extracted/$folderKey/icon0.png")
    return if (iconFile.exists() && iconFile.isFile) iconFile.absolutePath else null
}

@Composable
private fun StoragePermissionGateScreen(onGrantClick: () -> Unit, onRecheckClick: () -> Unit) {
    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(text = "PGPS4 — Storage Permission Required", style = MaterialTheme.typography.headlineSmall)
            Text(text = "App mein entry ke liye pehle storage permission allow karo taaki /sdcard/PGPS4/pkg aur runtime folders access ho sakein.")
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onGrantClick) { Text("Allow Storage") }
                Button(onClick = onRecheckClick) { Text("Check Again") }
            }
        }
    }
}

@Composable
private fun Pgps4HomeScreen(
    activeSection: String,
    onChangeSection: (String) -> Unit,
    folderLabel: String,
    runtimeState: FexRuntimeState?,
    vfsState: Ps4VfsState?,
    nativeInfo: String,
    jitCpuInfo: String,
    guestVaInfo: String,
    fastmemResult: String,
    hleKernelResult: String,
    gnmPm4Result: String,
    gcnDecoderResult: String,
    vkTriangleResult: String,
    vulkanInfo: String,
    vulkanPs4Compat: String,
    spirvComputeResult: String,
    vulkanLoopRunning: Boolean,
    vulkanLoopStats: String,
    vramBenchResult: String,
    audioInfo: String,
    preflightReportText: String,
    onSurfaceChanged: (Surface?) -> Unit,
    onToggleVulkanLoop: () -> Unit,
    onRunVkTriangle: () -> Unit,
    onRunGcnDecoder: () -> Unit,
    onRunSpirvCompute: () -> Unit,
    onRunFastmemTrap: () -> Unit,
    onRunHleKernelTest: () -> Unit,
    onRunGnmPm4Test: () -> Unit,
    onRunVramBench: () -> Unit,
    onPlayAudioTone: () -> Unit,
    controllerState: DualShockState,
    nativePadPacket: String,
    onVirtualPadButton: (String) -> Unit,
    onClearPadButtons: () -> Unit,
    pkgItems: List<PkgInfo>,
    selectedPkg: PkgInfo?,
    unpackedGames: List<Ps4BinaryInfo>,
    inspectedBin: Ps4BinaryInfo?,
    matchedNids: List<OrbisNidEntry>,
    elfLoaderResult: String,
    onSelectPkg: (PkgInfo) -> Unit,
    onSelectBin: (Ps4BinaryInfo) -> Unit,
    onPlaySelectedGame: () -> Unit,
    onRunGuestLoaderDryRun: () -> Unit,
    onPickElfClick: () -> Unit,
    onImportSprxClick: () -> Unit,
    pkgInstallActive: Boolean,
    pkgInstallProgress: Float,
    pkgInstallStatus: String,
    onInstallPkg: () -> Unit,
    onCancelPkgInstall: () -> Unit,
    onExtractPkgMeta: () -> Unit,
    onDeleteSelectedPkg: () -> Unit,
    onImportPkgClick: () -> Unit,
    onSelectFolderClick: () -> Unit,
    onPickFexBinClick: () -> Unit,
    onStageInternalClick: () -> Unit,
    onPickRootfsClick: () -> Unit,
    onClearRootfsClick: () -> Unit,
    onSyncConfigClick: () -> Unit,
    onUpdateFexConfig: (Int, Boolean, Boolean) -> Unit,
    onProbeFexClick: (String?, String?, Boolean) -> Unit,
    onExportPreflightClick: () -> Unit,
    onSnapshotClick: () -> Unit,
    onClearLogsClick: () -> Unit,
    onRefreshGamepads: () -> Unit,
    onRefreshAll: () -> Unit
) {
    var showConfigJson by remember { mutableStateOf(false) }
    var logMode by remember { mutableStateOf("probe") }
    var gamesSubView by remember { mutableStateOf("list") }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = "PGPS4 (ARM64 + FEX)", style = MaterialTheme.typography.headlineSmall)
            val headerCtx = androidx.compose.ui.platform.LocalContext.current
            val headerTick = (headerCtx as? MainActivity)?.inbuiltRefreshTick?.value ?: 0
            val inbuiltSummary = remember(headerTick, vfsState) { RuntimeEngine.getInbuiltStatusSummary(headerCtx) }
            Text(text = inbuiltSummary, style = MaterialTheme.typography.bodySmall)
            Text(text = vfsState?.summaryLine() ?: "VFS:Pending", style = MaterialTheme.typography.bodySmall)

            Pgps4TabBar(
                activeSection = activeSection,
                gamesCount = pkgItems.size + unpackedGames.size,
                padsCount = controllerState.connectedGamepads.size,
                onChangeSection = onChangeSection
            )

            when (activeSection) {
                "patches" -> PatchesSettingsTab(context = headerCtx)
                "graphics" -> GraphicsSettingsTab(context = headerCtx)
                "system" -> AudioSystemSettingsTab(context = headerCtx)
                "fex" -> {
                    val curThreads = runtimeState?.configuredThreads ?: 4
                    val curTso = runtimeState?.tsoEnabled ?: true
                    val curMb = runtimeState?.multiblockEnabled ?: true

                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(text = "FEX Dir: ${runtimeState?.fexDirPath ?: "/sdcard/PGPS4/runtime/fex"}", style = MaterialTheme.typography.bodySmall)
                        Text(text = "Readiness: ${runtimeState?.readinessDetail() ?: "N/A"}", style = MaterialTheme.typography.bodySmall)
                        Text(text = "Interpreter: ${runtimeState?.fexInterpreterHint ?: "N/A"}", style = MaterialTheme.typography.bodySmall)
                        Text(text = "SDCard Exec: ${runtimeState?.nativeExecCheck ?: "N/A"} | ${runtimeState?.sdcardNoExecInfo ?: ""}", style = MaterialTheme.typography.bodySmall)
                        Text(text = "Internal Exec: ${runtimeState?.internalExecCheck ?: "N/A"} | ${runtimeState?.internalNoExecInfo ?: ""}", style = MaterialTheme.typography.bodySmall)

                        Text(text = "PS4 VFS & Firmware Modules", style = MaterialTheme.typography.titleSmall)
                        Text(text = "VFS Root: ${vfsState?.vfsRootPath ?: "/sdcard/PGPS4/vfs"}", style = MaterialTheme.typography.bodySmall)
                        Text(
                            text = "Installed SPRX(${vfsState?.installedModules?.size ?: 0}): ${vfsState?.installedModules?.take(8)?.joinToString(", ")?.ifEmpty { "None" } ?: "None"}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Button(onClick = onImportSprxClick) { Text("Import PS4 .SPRX") }

                        Text(text = "Config: Threads=$curThreads | TSO=${if (curTso) "ON" else "OFF"} | Multiblock=${if (curMb) "ON" else "OFF"}", style = MaterialTheme.typography.bodySmall)
                        if (pkgInstallActive || pkgInstallStatus.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0x227C4DFF), RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(text = pkgInstallStatus, style = MaterialTheme.typography.bodySmall)
                            if (pkgInstallActive) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .background(Color(0x33FFFFFF), RoundedCornerShape(3.dp))
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(pkgInstallProgress.coerceIn(0.02f, 1f))
                                            .height(6.dp)
                                            .background(Color(0xFF7C4DFF), RoundedCornerShape(3.dp))
                                    )
                                }
                            }
                        }
                    }

                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { onUpdateFexConfig((curThreads - 1).coerceAtLeast(1), curTso, curMb) }) { Text("T-") }
                            Button(onClick = { onUpdateFexConfig((curThreads + 1).coerceAtMost(16), curTso, curMb) }) { Text("T+") }
                            Button(onClick = { onUpdateFexConfig(curThreads, !curTso, curMb) }) { Text("TSO:${if (curTso) "ON" else "OFF"}") }
                            Button(onClick = { onUpdateFexConfig(curThreads, curTso, !curMb) }) { Text("MB:${if (curMb) "ON" else "OFF"}") }
                        }

                        val subdirs = runtimeState?.rootfsSubdirsPresent ?: emptyList()
                        Text(text = "RootFS Subdirs: ${if (subdirs.isEmpty()) "None" else subdirs.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                        val keyPaths = runtimeState?.rootfsKeyPathsPresent ?: emptyList()
                        Text(text = "RootFS Key Paths: ${if (keyPaths.isEmpty()) "None" else keyPaths.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onPickFexBinClick) { Text("Load FEX") }
                            Button(onClick = onStageInternalClick) { Text("Stage Internal") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onPickRootfsClick) { Text("Load RootFS") }
                            Button(onClick = onClearRootfsClick) { Text("Clear RootFS") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onSyncConfigClick) { Text("Reset Cfg") }
                            Button(onClick = { showConfigJson = !showConfigJson }) { Text(if (showConfigJson) "Hide Cfg" else "View Cfg") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onProbeFexClick("--version", null, false) }) { Text("SD --ver") }
                            Button(onClick = { onProbeFexClick("--version", null, true) }) { Text("Int --ver") }
                            Button(onClick = { onProbeFexClick("--help", null, true) }) { Text("Int --help") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onProbeFexClick(null, null, true) }) { Text("Int Bare") }
                            Button(onClick = { onProbeFexClick("--rootfs", "/sdcard/PGPS4/runtime/fex/rootfs", true) }) { Text("Int RootFS") }
                        }
                        if (showConfigJson) {
                            Text(text = runtimeState?.fexConfigContent ?: "Config unavailable", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }

                "gpu" -> {
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val gpuCtx = androidx.compose.ui.platform.LocalContext.current
                        val mainAct = gpuCtx as? MainActivity
                        val gpuTick = mainAct?.inbuiltRefreshTick?.value ?: 0
                        val currentDrvMode = remember(gpuTick) { RuntimeEngine.getDriverMode(gpuCtx) }
                        val turnipList = remember(gpuTick) { GameConfigManager.listTurnipDrivers(gpuCtx) }
                        val activeTurnipId = remember(gpuTick) { GameConfigManager.getActiveTurnipId(gpuCtx) }
                        val currentRes = remember(gpuTick) { RuntimeEngine.getSavedResolution(gpuCtx) }
                        val currentVram = remember(gpuTick) { RuntimeEngine.getVortekMemoryMb(gpuCtx) }
                        val checklist = remember(gpuTick, vfsState) { RuntimeEngine.getInbuiltChecklist(gpuCtx) }

                        Text(text = "Inbuilt PS4 Core, Drivers & Assets", style = MaterialTheme.typography.titleMedium)
                        checklist.forEach { item ->
                            Text(text = item, style = MaterialTheme.typography.bodySmall)
                        }
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = {
                                RuntimeEngine.setDriverMode(gpuCtx, "system")
                                mainAct?.inbuiltRefreshTick?.let { it.value++ }
                            }) { Text(if (currentDrvMode == "system") "[✓] System Adreno" else "System Adreno") }
                            Button(onClick = {
                                RuntimeEngine.setDriverMode(gpuCtx, "turnip")
                                mainAct?.inbuiltRefreshTick?.let { it.value++ }
                            }) { Text(if (currentDrvMode == "turnip") "[✓] Turnip Mode" else "Turnip Mode") }
                            Button(onClick = { mainAct?.launchTurnipDriverPicker() }) { Text("Import Turnip ZIP") }
                        }
                        if (turnipList.isNotEmpty()) {
                            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                turnipList.forEach { drv ->
                                    val selected = currentDrvMode == "turnip" && (activeTurnipId == drv.id || (activeTurnipId.isBlank() && drv == turnipList.first()))
                                    Button(onClick = {
                                        GameConfigManager.setActiveTurnipDriver(gpuCtx, drv)
                                        mainAct?.inbuiltRefreshTick?.let { it.value++ }
                                    }) { Text(if (selected) "[✓] ${drv.displayName}" else drv.displayName) }
                                }
                            }
                        }
                        Text(text = "Resolution (${currentRes.label}) & Vortek VRAM (${currentVram}MB)", style = MaterialTheme.typography.titleSmall)
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            RuntimeEngine.resolutionOptions.forEach { opt ->
                                Button(onClick = {
                                    RuntimeEngine.saveResolution(gpuCtx, opt)
                                    mainAct?.inbuiltRefreshTick?.let { it.value++ }
                                }) { Text(if (currentRes.label == opt.label) "[✓] ${opt.label}" else opt.label) }
                            }
                        }
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(4096, 6144, 8192).forEach { mb ->
                                Button(onClick = {
                                    RuntimeEngine.setVortekMemoryMb(gpuCtx, mb)
                                    mainAct?.inbuiltRefreshTick?.let { it.value++ }
                                }) { Text(if (currentVram == mb) "[✓] ${mb / 1024}GB VRAM" else "${mb / 1024}GB VRAM") }
                            }
                            Button(onClick = { mainAct?.launchRuntimeZipPicker() }) { Text("Import Runtime") }
                            Button(onClick = { mainAct?.launchSprxModulePicker() }) { Text("Import SPRX") }
                        }

                        Text(text = "Live Vulkan Surface (RenderPass + GraphicsPipeline)", style = MaterialTheme.typography.titleMedium)
                        AndroidView(
                            modifier = Modifier.fillMaxWidth().height(120.dp),
                            factory = { ctx ->
                                SurfaceView(ctx).apply {
                                    holder.addCallback(object : SurfaceHolder.Callback {
                                        override fun surfaceCreated(holder: SurfaceHolder) { onSurfaceChanged(holder.surface) }
                                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { onSurfaceChanged(holder.surface) }
                                        override fun surfaceDestroyed(holder: SurfaceHolder) { onSurfaceChanged(null) }
                                    })
                                }
                            }
                        )
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onToggleVulkanLoop) { Text(if (vulkanLoopRunning) "Stop Loop" else "60fps Loop") }
                            Button(onClick = onRunVkTriangle) { Text("Draw RGB Tri") }
                            Button(onClick = onRunSpirvCompute) { Text("SPIR-V Comp") }
                        }
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onRunGcnDecoder) { Text("GCN Shader") }
                            Button(onClick = onRunGnmPm4Test) { Text("GNM PM4") }
                            Button(onClick = onRunHleKernelTest) { Text("HLE Kernel") }
                        }
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onRunFastmemTrap) { Text("Fastmem Trap") }
                            Button(onClick = onRunVramBench) { Text("64MB VRAM") }
                            Button(onClick = onPlayAudioTone) { Text("48kHz Audio") }
                            Button(onClick = onRefreshAll) { Text("Re-Probe") }
                        }
                        Text(text = vulkanLoopStats, style = MaterialTheme.typography.bodySmall)
                        Text(text = vkTriangleResult, style = MaterialTheme.typography.bodySmall)
                        Text(text = spirvComputeResult, style = MaterialTheme.typography.bodySmall)
                        Text(text = gcnDecoderResult, style = MaterialTheme.typography.bodySmall)
                        Text(text = gnmPm4Result, style = MaterialTheme.typography.bodySmall)
                        Text(text = hleKernelResult, style = MaterialTheme.typography.bodySmall)
                        Text(text = fastmemResult, style = MaterialTheme.typography.bodySmall)
                        Text(text = vramBenchResult, style = MaterialTheme.typography.bodySmall)
                        Text(text = audioInfo, style = MaterialTheme.typography.bodySmall)

                        Text(text = "Vulkan GPU", style = MaterialTheme.typography.titleMedium)
                        Text(text = vulkanInfo, style = MaterialTheme.typography.bodySmall)
                        Text(text = "PS4 GNM -> Vulkan Compatibility", style = MaterialTheme.typography.titleMedium)
                        Text(text = vulkanPs4Compat, style = MaterialTheme.typography.bodySmall)
                        Text(text = "Guest VA Space & JIT / ARM64 ISA", style = MaterialTheme.typography.titleMedium)
                        Text(text = guestVaInfo, style = MaterialTheme.typography.bodySmall)
                        Text(text = jitCpuInfo, style = MaterialTheme.typography.bodySmall)
                        Text(text = "Native OS & Memory", style = MaterialTheme.typography.titleMedium)
                        Text(text = nativeInfo, style = MaterialTheme.typography.bodySmall)
                        Text(text = "ABIs: ${runtimeState?.supportedAbis?.joinToString(", ") ?: "N/A"}", style = MaterialTheme.typography.bodySmall)
                    }
                }

                "pad" -> {
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(text = "DualShock 4 (Native OrbisPad Bridge)", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onRefreshGamepads) { Text("Scan Controllers") }
                            Button(onClick = onClearPadButtons) { Text("Clear Pad") }
                        }
                        if (controllerState.connectedGamepads.isEmpty()) {
                            Text(text = "Koi physical gamepad connected nahi mila.", style = MaterialTheme.typography.bodySmall)
                        } else {
                            controllerState.connectedGamepads.forEach { pad -> Text(text = "• $pad", style = MaterialTheme.typography.bodySmall) }
                        }
                        Text(text = "OrbisPad Mask: ${controllerState.orbisPadBitmaskHex()}", style = MaterialTheme.typography.titleSmall)
                        Text(text = nativePadPacket, style = MaterialTheme.typography.bodySmall)
                        Text(
                            text = "Pressed: ${if (controllerState.pressedButtons.isEmpty()) "None" else controllerState.pressedButtons.joinToString(", ")}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(text = controllerState.sticksSummary(), style = MaterialTheme.typography.bodySmall)
                        Text(text = "Last Event: ${controllerState.lastEvent}", style = MaterialTheme.typography.bodySmall)

                        Text(text = "Virtual DS4 Test Buttons (Tap to Hold/Release)", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { onVirtualPadButton("Cross (X)") }) { Text("Cross") }
                            Button(onClick = { onVirtualPadButton("Circle (O)") }) { Text("Circle") }
                            Button(onClick = { onVirtualPadButton("Square") }) { Text("Square") }
                            Button(onClick = { onVirtualPadButton("Triangle") }) { Text("Tri") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { onVirtualPadButton("L1") }) { Text("L1") }
                            Button(onClick = { onVirtualPadButton("R1") }) { Text("R1") }
                            Button(onClick = { onVirtualPadButton("Options") }) { Text("Opt") }
                            Button(onClick = { onVirtualPadButton("Share") }) { Text("Share") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { onVirtualPadButton("D-Up") }) { Text("Up") }
                            Button(onClick = { onVirtualPadButton("D-Down") }) { Text("Down") }
                            Button(onClick = { onVirtualPadButton("D-Left") }) { Text("Left") }
                            Button(onClick = { onVirtualPadButton("D-Right") }) { Text("Right") }
                        }
                    }
                }

                "logs" -> {
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(text = "Last Probe: ${runtimeState?.lastProbeSummary ?: "N/A"}", style = MaterialTheme.typography.bodySmall)
                        Text(text = "Log Dir: ${runtimeState?.fexDirPath ?: "/sdcard/PGPS4/runtime/fex"}/logs", style = MaterialTheme.typography.bodySmall)
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = {
                                logMode = "preflight"
                                onExportPreflightClick()
                            }) { Text("Preflight Report") }
                            Button(onClick = {
                                logMode = "probe"
                                onSnapshotClick()
                            }) { Text("Snapshot") }
                            Button(onClick = { logMode = if (logMode == "stderr") "probe" else "stderr" }) {
                                Text(if (logMode == "stderr") "Probe Log" else "FEX_LOG")
                            }
                            Button(onClick = onClearLogsClick) { Text("Clear") }
                        }
                        val logDisplay = when (logMode) {
                            "preflight" -> preflightReportText
                            "stderr" -> runtimeState?.fexStderrLogText ?: "fex_stderr.log empty."
                            else -> runtimeState?.fullProbeLog ?: "No log available"
                        }
                        Text(text = logDisplay, style = MaterialTheme.typography.bodySmall)
                    }
                }

                else -> {
                    Text(text = "Source: $folderLabel", style = MaterialTheme.typography.bodySmall)
                    if (selectedPkg != null) {
                        val iconPath = findExtractedIconPath(selectedPkg)
                        val titleLine = selectedPkg.sfoTitle ?: selectedPkg.detectedTitleId ?: "No Title/CUSA"
                        val verPart = listOfNotNull(
                            selectedPkg.sfoAppVer?.let { "v$it" },
                            selectedPkg.sfoCategory,
                            selectedPkg.sfoSystemVer?.let { "fw:$it" }
                        ).joinToString(" | ")
                        val boundsTag = if (selectedPkg.tableOffsetInBounds) "off:OK" else "off:OOB"
                        val stateTag = when {
                            selectedPkg.sizeBytes <= 0L -> "Empty(0B)"
                            selectedPkg.isTruncatedHeader -> "Truncated(<4B)"
                            selectedPkg.isCntPkg -> "CNT ($boundsTag, ${selectedPkg.parsedEntries.size} tbl)"
                            else -> "Non-CNT"
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            GameIconThumb(iconPath)
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(text = "PKG [$stateTag]: $titleLine (${selectedPkg.formattedSize()})", style = MaterialTheme.typography.bodySmall)
                                if (selectedPkg.contentId != null || verPart.isNotEmpty()) {
                                    Text(text = listOfNotNull(selectedPkg.contentId, verPart.ifEmpty { null }).joinToString(" • "), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }

                    if (inspectedBin != null) {
                        val hleReport = remember(inspectedBin.detectedModules) { Ps4HleRegistry.analyzeModules(inspectedBin.detectedModules) }
                        val vfsMatch = remember(inspectedBin.detectedModules, vfsState?.installedModules) {
                            Ps4VfsManager.matchBinaryImports(inspectedBin.detectedModules, vfsState?.installedModules ?: emptyList())
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            GameIconThumb(inspectedBin.iconPath)
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                val binLabel = inspectedBin.sfoTitle ?: inspectedBin.name
                                Text(text = "ELF/SELF: $binLabel | ${inspectedBin.format} | ${inspectedBin.elfMachine}/${inspectedBin.elfType} | CRC:${inspectedBin.headerCrc32Hex}", style = MaterialTheme.typography.bodySmall)
                                Text(text = "Entry:${inspectedBin.entryPointHex} | Segs:${inspectedBin.segments.size}/${inspectedBin.programHeaders} | Dyn:${inspectedBin.dynamicTagsCount} | NIDs:${matchedNids.size}", style = MaterialTheme.typography.bodySmall)
                                Text(text = "Load:${inspectedBin.formattedLoadFootprint()} | $vfsMatch", style = MaterialTheme.typography.bodySmall)
                                Text(text = "HLE(${hleReport.totalDetected}): ${hleReport.summaryLine()}", style = MaterialTheme.typography.bodySmall)
                                Text(text = "Loader: $elfLoaderResult", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }

                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (inspectedBin != null && inspectedBin.filePath != null) {
                            Button(onClick = onPlaySelectedGame) { Text("Play Game") }
                            Button(onClick = onRunGuestLoaderDryRun) { Text("Load FSELF") }
                        }
                        Button(onClick = onSelectFolderClick) { Text("Folder") }
                        Button(onClick = onImportPkgClick) { Text("Import PKG") }
                        Button(onClick = onPickElfClick) { Text("Inspect ELF/SELF") }
                        Button(onClick = { gamesSubView = if (gamesSubView == "nids") "list" else "nids" }) {
                            Text(if (gamesSubView == "nids") "Hide NIDs" else "Orbis NIDs")
                        }
                        if (inspectedBin != null && inspectedBin.segments.isNotEmpty()) {
                            Button(onClick = { gamesSubView = if (gamesSubView == "segs") "list" else "segs" }) {
                                Text(if (gamesSubView == "segs") "Hide Segs" else "ELF Segs")
                            }
                        }
                        if (selectedPkg != null && selectedPkg.filePath != null) {
                            Button(onClick = onInstallPkg, enabled = !pkgInstallActive) {
                                Text(if (pkgInstallActive) "Installing..." else "Install PKG")
                            }
                            if (pkgInstallActive) {
                                Button(onClick = onCancelPkgInstall) { Text("Cancel") }
                            }
                            Button(onClick = onExtractPkgMeta, enabled = !pkgInstallActive) { Text("Extract Meta") }
                            Button(onClick = { gamesSubView = if (gamesSubView == "entries") "list" else "entries" }) {
                                Text(if (gamesSubView == "entries") "Hide Table" else "Entries")
                            }
                            Button(onClick = onDeleteSelectedPkg) { Text("Delete") }
                        }
                        Button(onClick = onRefreshAll) { Text("Refresh") }
                    }

                    when (gamesSubView) {
                        "nids" -> {
                            val listToShow = if (matchedNids.isNotEmpty()) matchedNids else Ps4NidResolver.knownNidTable
                            val headerMsg = if (matchedNids.isNotEmpty()) {
                                "Matched PS4 NIDs in binary (${matchedNids.size}):"
                            } else {
                                "Core Orbis HLE NID Table (${listToShow.size} APIs):"
                            }
                            Text(text = headerMsg, style = MaterialTheme.typography.bodySmall)
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                items(listToShow) { nid ->
                                    Text(text = "${nid.nid} -> ${nid.symbol} [${nid.subsystem}]", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }

                        "segs" -> {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                items(inspectedBin?.segments ?: emptyList()) { seg ->
                                    Text(text = "• ${seg.summary()}", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }

                        "entries" -> {
                            val entries = selectedPkg?.parsedEntries ?: emptyList()
                            if (entries.isEmpty()) {
                                Text(text = "Koi parsed CNT entries nahi mili.", style = MaterialTheme.typography.bodySmall)
                            } else {
                                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    items(entries) { entry ->
                                        Text(
                                            text = "${entry.idHex()} ${entry.knownName} — off:0x${java.lang.Long.toHexString(entry.offset)} (${entry.size}B)",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                }
                            }
                        }

                        else -> {
                            if (pkgItems.isEmpty() && unpackedGames.isEmpty()) {
                                Text(text = "Koi PKG ya unpacked eboot.bin nahi mila. Folder se /sdcard/games ya CUSA folder choose karo.")
                            } else {
                                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(unpackedGames) { bin ->
                                        val titlePart = bin.sfoTitle ?: bin.sfoTitleId ?: bin.name
                                        Text(
                                            text = "• [eboot] $titlePart (${bin.formattedSize()}) [${bin.format}, ${bin.elfMachine}/${bin.elfType}, ${bin.segments.size} segs]",
                                            modifier = Modifier.clickable { onSelectBin(bin) }
                                        )
                                    }
                                    items(pkgItems) { pkg ->
                                        val titlePart = pkg.sfoTitle ?: pkg.detectedTitleId
                                        val idPart = titlePart?.let { " | $it" } ?: ""
                                        val activeMark = if (selectedPkg?.name == pkg.name) "[Selected] " else ""
                                        val boundsTag = if (pkg.tableOffsetInBounds) "OK" else "OOB"
                                        val headerLabel = when {
                                            pkg.sizeBytes <= 0L -> "Empty$idPart"
                                            pkg.isTruncatedHeader -> "Truncated(<4B)$idPart"
                                            pkg.isCntPkg -> "CNT e:${pkg.entryCount} off:0x${java.lang.Long.toHexString(pkg.tableOffset)}($boundsTag)$idPart"
                                            else -> "Non-CNT ${pkg.magicHex}$idPart"
                                        }
                                        Text(
                                            text = "• $activeMark${pkg.name} — ${pkg.formattedSize()} [$headerLabel]",
                                            modifier = Modifier.clickable { onSelectPkg(pkg) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
