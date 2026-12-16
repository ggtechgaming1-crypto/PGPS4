package com.ggtech.pgps4

import android.os.ParcelFileDescriptor
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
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

    private var lastPolledGpuLogVer = -1L
    private val sessionPollRunnable = object : Runnable {
        override fun run() {
            if (playingBinState.value != null) {
                gameSessionStatusState.value = NativeRuntimeBridge.getGameSessionStatus()
                val curVer = GameBootManager.getGpuLogVersion()
                if (curVer != lastPolledGpuLogVer) {
                    lastPolledGpuLogVer = curVer
                    gameSessionLogState.value = GameBootManager.getGpuDriverLogText()
                }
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

        val pgps4ConsoleColors = androidx.compose.material3.darkColorScheme(
            primary = Color(0xFF1E88E5),
            onPrimary = Color.White,
            primaryContainer = Color(0xFF0D2B52),
            onPrimaryContainer = Color(0xFFD6E8FF),
            secondary = Color(0xFF38BDF8),
            onSecondary = Color(0xFF041322),
            background = Color(0xFF070B14),
            onBackground = Color(0xFFF1F5F9),
            surface = Color(0xFF0F172A),
            onSurface = Color(0xFFF1F5F9),
            surfaceVariant = Color(0xFF162038),
            onSurfaceVariant = Color(0xFFA5B4CF),
            outline = Color(0xFF2A3B5C)
        )
        setContent {
            MaterialTheme(colorScheme = pgps4ConsoleColors) {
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

                val rawFolder = listOfNotNull<String>(
                    probe?.titleId?.takeIf { it.isNotBlank() },
                    pkg.detectedTitleId?.takeIf { it.isNotBlank() },
                    pkgFile.nameWithoutExtension
                ).first().replace(Regex("[^A-Za-z0-9._-]"), "_")

                val gamesRoot = File(Environment.getExternalStorageDirectory(), "PGPS4/games").apply { mkdirs() }
                val outDir = File(gamesRoot, rawFolder).apply { mkdirs() }

                fun fmtBytes(bytes: Long): String {
                    val b = bytes.coerceAtLeast(0L)
                    return if (b >= 1024L * 1024L * 1024L) {
                        String.format(java.util.Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
                    } else {
                        String.format(java.util.Locale.US, "%.0f MB", b / (1024.0 * 1024.0))
                    }
                }

                fun fmtEta(sec: Long): String {
                    if (sec <= 0L || sec > 36000L) return ""
                    val m = sec / 60L
                    val s = sec % 60L
                    return if (m > 0L) " • ETA ${m}m ${s}s" else " • ETA ${s}s"
                }

                fun dirSizeBytes(dir: File): Long {
                    var sum = 0L
                    val stack = java.util.ArrayDeque<File>()
                    stack.add(dir)
                    while (stack.isNotEmpty()) {
                        val f = stack.removeLast()
                        val children = f.listFiles() ?: continue
                        for (c in children) {
                            if (c.isDirectory) stack.add(c) else sum += c.length()
                        }
                    }
                    return sum
                }

                val pkgFileBytes = pkgFile.length().coerceAtLeast(1L)
                val startMs = System.currentTimeMillis()
                val lastNativeCbMs = java.util.concurrent.atomic.AtomicLong(0L)
                val lastUiMs = java.util.concurrent.atomic.AtomicLong(0L)
                val extractRunning = java.util.concurrent.atomic.AtomicBoolean(true)

                fun pushProgress(doneRaw: Long, totalRaw: Long, currentFile: String?, force: Boolean = false) {
                    val now = System.currentTimeMillis()
                    if (!force && now - lastUiMs.get() < 150L && doneRaw < totalRaw) return
                    lastUiMs.set(now)
                    val total = if (totalRaw > 0L) totalRaw else pkgFileBytes
                    val done = doneRaw.coerceIn(0L, total)
                    val rem = (total - done).coerceAtLeast(0L)
                    val frac = (done.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
                    val pct = (frac * 100f).toInt().coerceIn(0, 100)
                    val remPct = (100 - pct).coerceIn(0, 100)
                    val elapsedSec = ((now - startMs).coerceAtLeast(250L)) / 1000.0
                    val speedBps = done / elapsedSec
                    val speedMb = speedBps / (1024.0 * 1024.0)
                    val etaSec = if (speedBps > 65536.0 && rem > 0L) (rem / speedBps).toLong() else 0L
                    val speedStr = if (speedMb >= 0.5) String.format(java.util.Locale.US, " • %.1f MB/s", speedMb) else ""
                    val etaStr = fmtEta(etaSec)
                    val cur = currentFile?.substringAfterLast('/')?.take(26)?.takeIf { it.isNotBlank() }
                    val curPart = if (cur != null) " • $cur" else ""
                    val msg = "$rawFolder | Done: ${fmtBytes(done)} ($pct%) • Left: ${fmtBytes(rem)} ($remPct%) / ${fmtBytes(total)}$speedStr$etaStr$curPart"
                    runOnUiThread {
                        pkgInstallProgressState.value = frac
                        pkgInstallStatusState.value = msg
                    }
                }

                val listener = object : PkgProgressListener {
                    override fun onProgress(doneBytes: Long, totalBytes: Long, currentFile: String?) {
                        lastNativeCbMs.set(System.currentTimeMillis())
                        pushProgress(doneBytes, totalBytes, currentFile, force = doneBytes >= totalBytes && totalBytes > 0L)
                    }
                }

                val pollThread = Thread({
                    while (extractRunning.get()) {
                        try {
                            Thread.sleep(600L)
                            if (!extractRunning.get()) break
                            val now = System.currentTimeMillis()
                            if (now - lastNativeCbMs.get() >= 1100L) {
                                val written = dirSizeBytes(outDir)
                                val estCap = (pkgFileBytes * 98L) / 100L
                                pushProgress(written.coerceAtMost(estCap), pkgFileBytes, null, force = true)
                            }
                        } catch (_: Throwable) {
                            break
                        }
                    }
                }, "PGPS4-PkgProgressPoll").apply {
                    isDaemon = true
                    start()
                }

                runOnUiThread {
                    pkgInstallStatusState.value = "$rawFolder | Done: 0 MB (0%) • Left: ${fmtBytes(pkgFileBytes)} (100%) / ${fmtBytes(pkgFileBytes)}"
                }

                val res = try {
                    var r = ParcelFileDescriptor.open(pkgFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                        PkgExtractor.nativeExtract(pfd.fd, outDir.absolutePath, null, listener)
                    }
                    if (r.status == PkgStatus.NEED_PASSCODE) {
                        runOnUiThread {
                            pkgInstallStatusState.value = "Retrying $rawFolder with fPKG default passcode..."
                        }
                        r = ParcelFileDescriptor.open(pkgFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                            PkgExtractor.nativeExtract(
                                pfd.fd,
                                outDir.absolutePath,
                                "00000000000000000000000000000000",
                                listener
                            )
                        }
                    }
                    r
                } finally {
                    extractRunning.set(false)
                    try { pollThread.interrupt() } catch (_: Throwable) {}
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
private fun GameIconThumb(
    iconPath: String?,
    boxSize: androidx.compose.ui.unit.Dp = 82.dp,
    fallbackTag: String = "PS4"
) {
    val bmp = remember(iconPath) {
        if (iconPath == null) null
        else try {
            val f = File(iconPath)
            if (f.exists() && f.isFile) {
                BitmapFactory.decodeFile(iconPath, BitmapFactory.Options().apply { inSampleSize = 2 })?.asImageBitmap()
            } else null
        } catch (_: Throwable) {
            null
        }
    }
    Box(
        modifier = Modifier
            .size(boxSize)
            .background(Color(0xFF13223F), RoundedCornerShape(14.dp))
            .border(1.dp, Color(0xFF2E5BFF), RoundedCornerShape(14.dp)),
        contentAlignment = androidx.compose.ui.Alignment.Center
    ) {
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "Game Cover",
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(14.dp))
            )
        } else {
            Text(
                text = fallbackTag,
                color = Color(0xFF60A5FA),
                fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold,
                style = MaterialTheme.typography.titleMedium
            )
        }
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
    var logMode by remember { mutableStateOf("system") }
    var gamesSubView by remember { mutableStateOf("list") }
    var showTechDetails by remember { mutableStateOf(false) }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = Color(0xFF070B14)
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val headerCtx = androidx.compose.ui.platform.LocalContext.current
            val headerTick = (headerCtx as? MainActivity)?.inbuiltRefreshTick?.value ?: 0
            val drvBadge = remember(headerTick) {
                val d = if (RuntimeEngine.getDriverMode(headerCtx) == "turnip") "Turnip" else "System"
                val r = RuntimeEngine.getSavedResolution(headerCtx).label
                "$d • $r"
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 5.dp, height = 22.dp)
                            .background(Color(0xFF1E88E5), RoundedCornerShape(3.dp))
                    )
                    Text(
                        text = "PGPS4",
                        color = Color.White,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold
                    )
                }
                Box(
                    modifier = Modifier
                        .background(Color(0xFF111A2E), RoundedCornerShape(14.dp))
                        .border(1.dp, Color(0xFF233559), RoundedCornerShape(14.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = drvBadge,
                        color = Color(0xFF7DD3FC),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold
                    )
                }
            }

            Pgps4TabBar(
                activeSection = activeSection,
                gamesCount = pkgItems.size + unpackedGames.size,
                padsCount = controllerState.connectedGamepads.size,
                onChangeSection = onChangeSection
            )


            if (pkgInstallActive || pkgInstallStatus.isNotEmpty()) {
                val pctDone = (pkgInstallProgress.coerceIn(0f, 1f) * 100f).toInt().coerceIn(0, 100)
                val pctLeft = (100 - pctDone).coerceIn(0, 100)
                val isErrorStatus = !pkgInstallActive && (
                    pkgInstallStatus.contains("failed", ignoreCase = true) ||
                    pkgInstallStatus.contains("error", ignoreCase = true) ||
                    pkgInstallStatus.contains("cancelled", ignoreCase = true) ||
                    pkgInstallStatus.contains("passcode", ignoreCase = true)
                )
                val isCompleteStatus = !pkgInstallActive && !isErrorStatus && pctDone >= 100
                val barColor = when {
                    isErrorStatus -> Color(0xFFEF4444)
                    isCompleteStatus -> Color(0xFF22C55E)
                    else -> Color(0xFF00B4FF)
                }
                val borderColor = when {
                    isErrorStatus -> Color(0xFF7F1D1D)
                    isCompleteStatus -> Color(0xFF14532D)
                    else -> Color(0xFF1D4ED8)
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF0F1A30), RoundedCornerShape(12.dp))
                        .border(1.dp, borderColor, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Text(
                            text = when {
                                pkgInstallActive -> "Installing PKG  •  $pctDone% Done  |  $pctLeft% Left"
                                isCompleteStatus -> "PKG Installed  •  100% Done  |  0% Left"
                                else -> "PKG Install Status"
                            },
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (pkgInstallActive) {
                            androidx.compose.material3.OutlinedButton(
                                onClick = onCancelPkgInstall,
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text(
                                    text = "Cancel",
                                    color = Color(0xFFFCA5A5),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                                )
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                            .background(Color(0xFF1E293B), RoundedCornerShape(5.dp))
                            .border(1.dp, Color(0xFF334155), RoundedCornerShape(5.dp))
                    ) {
                        val fillFraction = when {
                            isCompleteStatus -> 1f
                            pkgInstallActive -> pkgInstallProgress.coerceIn(0.015f, 1f)
                            else -> pkgInstallProgress.coerceIn(0f, 1f)
                        }
                        if (fillFraction > 0f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(fillFraction)
                                    .height(10.dp)
                                    .background(barColor, RoundedCornerShape(5.dp))
                            )
                        }
                    }
                    Text(
                        text = pkgInstallStatus,
                        color = Color(0xFF93C5FD),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }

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
                                    val gCfg = GameConfigManager.loadConfig(gpuCtx, "global")
                                    GameConfigManager.saveConfig(gpuCtx, "global", gCfg.copy(resLabel = opt.label))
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
                    MainLogsTab(
                        context = headerCtx,
                        lastProbeSummary = runtimeState?.lastProbeSummary ?: "N/A",
                        fexDirPath = runtimeState?.fexDirPath ?: "/sdcard/PGPS4/runtime/fex",
                        fexStderrLogText = runtimeState?.fexStderrLogText ?: "fex_stderr.log empty.",
                        fullProbeLog = runtimeState?.fullProbeLog ?: "No log available",
                        preflightReportText = preflightReportText,
                        logMode = logMode,
                        onLogModeChange = { logMode = it },
                        onExportPreflightClick = onExportPreflightClick,
                        onSnapshotClick = onSnapshotClick,
                        onClearLogsClick = onClearLogsClick
                    )
                }

                else -> {
                    val activeIcon = inspectedBin?.iconPath ?: findExtractedIconPath(selectedPkg)
                    val activeTitle = inspectedBin?.sfoTitle
                        ?: selectedPkg?.sfoTitle
                        ?: inspectedBin?.sfoTitleId
                        ?: selectedPkg?.detectedTitleId
                        ?: inspectedBin?.name
                        ?: selectedPkg?.name
                        ?: "Select a Game"
                    val activeSub = listOfNotNull(
                        inspectedBin?.sfoTitleId ?: selectedPkg?.detectedTitleId,
                        selectedPkg?.sfoAppVer?.let { "v$it" },
                        inspectedBin?.formattedSize() ?: selectedPkg?.formattedSize()
                    ).joinToString(" • ").ifEmpty { "Ready" }
                    val canPlay = inspectedBin != null && inspectedBin.filePath != null

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // Hero Console Banner: Icon + Title + PLAY button side-by-side (visible in both Portrait & Landscape)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    brush = androidx.compose.ui.graphics.Brush.horizontalGradient(
                                        listOf(Color(0xFF0E1B36), Color(0xFF13264D), Color(0xFF0C1529))
                                    ),
                                    shape = RoundedCornerShape(16.dp)
                                )
                                .border(1.dp, Color(0xFF284B8C), RoundedCornerShape(16.dp))
                                .padding(12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                GameIconThumb(
                                    iconPath = activeIcon,
                                    boxSize = 84.dp,
                                    fallbackTag = "PGPS4"
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = activeTitle,
                                        color = Color.White,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                        maxLines = 2,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = activeSub,
                                        color = Color(0xFF93C5FD),
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                                    ) {
                                        if (canPlay) {
                                            Button(
                                                onClick = onPlaySelectedGame,
                                                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                                    containerColor = Color(0xFF0070F3),
                                                    contentColor = Color.White
                                                ),
                                                shape = RoundedCornerShape(10.dp),
                                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 8.dp)
                                            ) {
                                                Text(
                                                    text = "▶ PLAY",
                                                    fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold,
                                                    style = MaterialTheme.typography.labelLarge
                                                )
                                            }
                                        } else if (selectedPkg != null && selectedPkg.filePath != null) {
                                            Button(
                                                onClick = onInstallPkg,
                                                enabled = !pkgInstallActive,
                                                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                                    containerColor = Color(0xFF0070F3),
                                                    contentColor = Color.White
                                                ),
                                                shape = RoundedCornerShape(10.dp)
                                            ) {
                                                Text(
                                                    text = if (pkgInstallActive) "Installing..." else "Install PKG",
                                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                                                )
                                            }
                                        }
                                        androidx.compose.material3.OutlinedButton(
                                            onClick = { showTechDetails = !showTechDetails },
                                            shape = RoundedCornerShape(10.dp),
                                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                                        ) {
                                            Text(
                                                text = if (showTechDetails) "Hide Info" else "Details",
                                                color = Color(0xFFCBD5E1),
                                                style = MaterialTheme.typography.labelMedium
                                            )
                                        }
                                    }
                                }
                            }
                        }


                        // Optional Technical Info (hidden by default so screen stays clean)
                        if (showTechDetails) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF0F172A), RoundedCornerShape(12.dp))
                                    .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(12.dp))
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(text = "Source: $folderLabel", color = Color(0xFF94A3B8), style = MaterialTheme.typography.bodySmall)
                                if (inspectedBin != null) {
                                    val hleReport = remember(inspectedBin.detectedModules) { Ps4HleRegistry.analyzeModules(inspectedBin.detectedModules) }
                                    val vfsMatch = remember(inspectedBin.detectedModules, vfsState?.installedModules) {
                                        Ps4VfsManager.matchBinaryImports(inspectedBin.detectedModules, vfsState?.installedModules ?: emptyList())
                                    }
                                    Text(text = "Binary: ${inspectedBin.format} | ${inspectedBin.elfMachine}/${inspectedBin.elfType} | CRC:${inspectedBin.headerCrc32Hex}", color = Color(0xFFCBD5E1), style = MaterialTheme.typography.bodySmall)
                                    Text(text = "Entry:${inspectedBin.entryPointHex} | Segs:${inspectedBin.segments.size}/${inspectedBin.programHeaders} | NIDs:${matchedNids.size}", color = Color(0xFFCBD5E1), style = MaterialTheme.typography.bodySmall)
                                    Text(text = "Load:${inspectedBin.formattedLoadFootprint()} | $vfsMatch", color = Color(0xFFCBD5E1), style = MaterialTheme.typography.bodySmall)
                                    Text(text = "HLE(${hleReport.totalDetected}): ${hleReport.summaryLine()}", color = Color(0xFFCBD5E1), style = MaterialTheme.typography.bodySmall)
                                }
                                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (canPlay) {
                                        androidx.compose.material3.OutlinedButton(onClick = onRunGuestLoaderDryRun) { Text("Load FSELF") }
                                    }
                                    androidx.compose.material3.OutlinedButton(onClick = onPickElfClick) { Text("Inspect ELF") }
                                    androidx.compose.material3.OutlinedButton(onClick = { gamesSubView = if (gamesSubView == "nids") "list" else "nids" }) {
                                        Text(if (gamesSubView == "nids") "Hide NIDs" else "NIDs")
                                    }
                                    if (inspectedBin != null && inspectedBin.segments.isNotEmpty()) {
                                        androidx.compose.material3.OutlinedButton(onClick = { gamesSubView = if (gamesSubView == "segs") "list" else "segs" }) {
                                            Text(if (gamesSubView == "segs") "Hide Segs" else "Segs")
                                        }
                                    }
                                    if (selectedPkg != null && selectedPkg.filePath != null) {
                                        androidx.compose.material3.OutlinedButton(onClick = onExtractPkgMeta, enabled = !pkgInstallActive) { Text("Extract Meta") }
                                        androidx.compose.material3.OutlinedButton(onClick = { gamesSubView = if (gamesSubView == "entries") "list" else "entries" }) {
                                            Text(if (gamesSubView == "entries") "Hide Table" else "Entries")
                                        }
                                    }
                                }
                            }
                        }

                        // Clean Action Row
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            androidx.compose.material3.OutlinedButton(onClick = onSelectFolderClick) { Text("Folder") }
                            androidx.compose.material3.OutlinedButton(onClick = onImportPkgClick) { Text("Import PKG") }
                            if (selectedPkg != null && selectedPkg.filePath != null) {
                                androidx.compose.material3.OutlinedButton(onClick = onInstallPkg, enabled = !pkgInstallActive) {
                                    Text(if (pkgInstallActive) "Installing..." else "Install PKG")
                                }
                                if (pkgInstallActive) {
                                    androidx.compose.material3.OutlinedButton(onClick = onCancelPkgInstall) { Text("Cancel") }
                                }
                                androidx.compose.material3.OutlinedButton(onClick = onDeleteSelectedPkg) { Text("Delete PKG") }
                            }
                            androidx.compose.material3.OutlinedButton(onClick = onRefreshAll) { Text("Refresh") }
                        }

                        // Game Library Shelf
                        when (gamesSubView) {
                            "nids" -> {
                                val listToShow = if (matchedNids.isNotEmpty()) matchedNids else Ps4NidResolver.knownNidTable
                                Text(text = "PS4 NIDs (${listToShow.size}):", color = Color(0xFF93C5FD), style = MaterialTheme.typography.bodySmall)
                                listToShow.take(80).forEach { nid ->
                                    Text(text = "${nid.nid} -> ${nid.symbol} [${nid.subsystem}]", color = Color(0xFFCBD5E1), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            "segs" -> {
                                (inspectedBin?.segments ?: emptyList()).forEach { seg ->
                                    Text(text = "• ${seg.summary()}", color = Color(0xFFCBD5E1), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            "entries" -> {
                                val entries = selectedPkg?.parsedEntries ?: emptyList()
                                if (entries.isEmpty()) {
                                    Text(text = "No parsed CNT entries.", color = Color(0xFF94A3B8), style = MaterialTheme.typography.bodySmall)
                                } else {
                                    entries.forEach { entry ->
                                        Text(
                                            text = "${entry.idHex()} ${entry.knownName} — off:0x${java.lang.Long.toHexString(entry.offset)} (${entry.size}B)",
                                            color = Color(0xFFCBD5E1),
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                }
                            }
                            else -> {
                                Text(
                                    text = "LIBRARY (${unpackedGames.size + pkgItems.size})",
                                    color = Color(0xFF94A3B8),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                                )
                                if (pkgItems.isEmpty() && unpackedGames.isEmpty()) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(Color(0xFF0F172A), RoundedCornerShape(12.dp))
                                            .padding(14.dp)
                                    ) {
                                        Text(
                                            text = "No games found. Tap 'Folder' or 'Import PKG' to add PS4 games.",
                                            color = Color(0xFF94A3B8),
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                } else {
                                    unpackedGames.forEach { bin ->
                                        val isSelected = inspectedBin?.filePath == bin.filePath
                                        val titlePart = bin.sfoTitle ?: bin.sfoTitleId ?: bin.name
                                        val subPart = listOfNotNull(bin.sfoTitleId, bin.formattedSize(), "Ready").joinToString(" • ")
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(
                                                    if (isSelected) Color(0xFF15284C) else Color(0xFF0F172A),
                                                    RoundedCornerShape(12.dp)
                                                )
                                                .border(
                                                    1.dp,
                                                    if (isSelected) Color(0xFF38BDF8) else Color(0xFF1E293B),
                                                    RoundedCornerShape(12.dp)
                                                )
                                                .clickable { onSelectBin(bin) }
                                                .padding(10.dp),
                                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            GameIconThumb(iconPath = bin.iconPath, boxSize = 48.dp, fallbackTag = "GAME")
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = titlePart,
                                                    color = Color.White,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = subPart,
                                                    color = Color(0xFF94A3B8),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    maxLines = 1
                                                )
                                            }
                                            if (isSelected && bin.filePath != null) {
                                                Button(
                                                    onClick = onPlaySelectedGame,
                                                    colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                                        containerColor = Color(0xFF0070F3),
                                                        contentColor = Color.White
                                                    ),
                                                    shape = RoundedCornerShape(8.dp),
                                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                                ) {
                                                    Text("▶", fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                                                }
                                            }
                                        }
                                    }
                                    pkgItems.forEach { pkg ->
                                        val isSelected = selectedPkg?.name == pkg.name
                                        val titlePart = pkg.sfoTitle ?: pkg.detectedTitleId ?: pkg.name
                                        val subPart = listOfNotNull(pkg.detectedTitleId, pkg.formattedSize(), "PKG").joinToString(" • ")
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(
                                                    if (isSelected) Color(0xFF15284C) else Color(0xFF0F172A),
                                                    RoundedCornerShape(12.dp)
                                                )
                                                .border(
                                                    1.dp,
                                                    if (isSelected) Color(0xFF38BDF8) else Color(0xFF1E293B),
                                                    RoundedCornerShape(12.dp)
                                                )
                                                .clickable { onSelectPkg(pkg) }
                                                .padding(10.dp),
                                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            GameIconThumb(iconPath = findExtractedIconPath(pkg), boxSize = 48.dp, fallbackTag = "PKG")
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = titlePart,
                                                    color = Color.White,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = subPart,
                                                    color = Color(0xFF94A3B8),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    maxLines = 1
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
    }
}
