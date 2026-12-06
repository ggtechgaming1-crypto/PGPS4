package com.ggtech.pgps4

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : ComponentActivity() {

    private var hasPermissionState = mutableStateOf(false)
    private var autoRequestedOnce = false
    private var activeTabState = mutableStateOf("games")
    private var pkgItemsState = mutableStateOf<List<PkgInfo>>(emptyList())
    private var selectedPkgState = mutableStateOf<PkgInfo?>(null)
    private var unpackedGamesState = mutableStateOf<List<Ps4BinaryInfo>>(emptyList())
    private var inspectedBinState = mutableStateOf<Ps4BinaryInfo?>(null)
    private var selectedFolderLabelState = mutableStateOf("Default: /sdcard/PGPS4/pkg")
    private var runtimeState = mutableStateOf<FexRuntimeState?>(null)
    private var nativeInfoState = mutableStateOf("Native:Pending")
    private var jitCpuInfoState = mutableStateOf("JIT/CPU:Pending")
    private var vulkanInfoState = mutableStateOf("Vulkan:Pending")
    private var vulkanPs4CompatState = mutableStateOf("PS4-Vulkan:Pending")
    private var controllerState = mutableStateOf(DualShockState())
    private var selectedTreeUri: Uri? = null

    private val pkgPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            importPkgFile(uri)
        }
    }

    private val binaryInspectorLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            Thread {
                val info = Ps4ElfInspector.inspectUri(contentResolver, uri)
                runOnUiThread {
                    inspectedBinState.value = info
                    Toast.makeText(
                        this,
                        "${info.format}: ${info.elfMachine}/${info.elfType} (${info.detectedModules.size} mods)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.start()
        }
    }

    private val gameFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri != null) {
            try {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                contentResolver.takePersistableUriPermission(treeUri, flags)
            } catch (_: Exception) {
            }
            selectedTreeUri = treeUri
            selectedFolderLabelState.value = treeUri.lastPathSegment ?: "Selected Game Folder"
            scanAndRefreshPkgs()
        }
    }

    private val fexBinPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null && hasStoragePermission()) {
            Thread {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                val res = FexRuntimeManager.installFexBinary(contentResolver, uri, rootDir)
                runOnUiThread {
                    runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                    res.fold(
                        onSuccess = {
                            Toast.makeText(this, "Installed FEXLoader binary", Toast.LENGTH_SHORT).show()
                        },
                        onFailure = { err ->
                            Toast.makeText(this, "FEXLoader failed: ${err.message}", Toast.LENGTH_LONG).show()
                        }
                    )
                }
            }.start()
        }
    }

    private val rootfsFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri != null && hasStoragePermission()) {
            Thread {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                val res = FexRuntimeManager.copyTreeToRootfs(contentResolver, treeUri, rootDir)
                runOnUiThread {
                    runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                    res.fold(
                        onSuccess = { count ->
                            Toast.makeText(this, "Copied $count RootFS files", Toast.LENGTH_SHORT).show()
                        },
                        onFailure = { err ->
                            Toast.makeText(this, "RootFS copy failed: ${err.message}", Toast.LENGTH_LONG).show()
                        }
                    )
                }
            }.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshHardwareInfo()
        refreshPermissionAndFiles()
        if (!hasPermissionState.value && !autoRequestedOnce) {
            autoRequestedOnce = true
            requestStoragePermission()
        }

        setContent {
            MaterialTheme {
                if (!hasPermissionState.value) {
                    StoragePermissionGateScreen(
                        onGrantClick = { requestStoragePermission() },
                        onRecheckClick = { refreshPermissionAndFiles() }
                    )
                } else {
                    Pgps4HomeScreen(
                        activeSection = activeTabState.value,
                        onChangeSection = { tab -> activeTabState.value = tab },
                        folderLabel = selectedFolderLabelState.value,
                        runtimeState = runtimeState.value,
                        nativeInfo = nativeInfoState.value,
                        jitCpuInfo = jitCpuInfoState.value,
                        vulkanInfo = vulkanInfoState.value,
                        vulkanPs4Compat = vulkanPs4CompatState.value,
                        controllerState = controllerState.value,
                        pkgItems = pkgItemsState.value,
                        selectedPkg = selectedPkgState.value,
                        unpackedGames = unpackedGamesState.value,
                        inspectedBin = inspectedBinState.value,
                        onSelectPkg = { pkg -> selectedPkgState.value = pkg },
                        onSelectBin = { bin -> inspectedBinState.value = bin },
                        onPickElfClick = { binaryInspectorLauncher.launch(arrayOf("*/*")) },
                        onExtractPkgMeta = { extractSelectedPkgMetadata() },
                        onDeleteSelectedPkg = { deleteSelectedPkgFile() },
                        onImportPkgClick = { pkgPickerLauncher.launch(arrayOf("*/*")) },
                        onSelectFolderClick = { gameFolderLauncher.launch(null) },
                        onPickFexBinClick = { fexBinPickerLauncher.launch(arrayOf("*/*")) },
                        onStageInternalClick = { stageFexInternal() },
                        onPickRootfsClick = { rootfsFolderLauncher.launch(null) },
                        onClearRootfsClick = { clearRootfsFolder() },
                        onSyncConfigClick = { syncFexConfig() },
                        onProbeFexClick = { flag, extra, internal -> runFexDiagnosticProbe(flag, extra, internal) },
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

    override fun onResume() {
        super.onResume()
        refreshHardwareInfo()
        refreshPermissionAndFiles()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val updated = DualShockInputMapper.applyKeyEvent(controllerState.value, event)
        if (updated != null) {
            controllerState.value = updated
            if (activeTabState.value == "pad" && event.keyCode != KeyEvent.KEYCODE_BACK) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val updated = DualShockInputMapper.applyMotionEvent(controllerState.value, ev)
        if (updated != null) {
            controllerState.value = updated
            if (activeTabState.value == "pad") {
                return true
            }
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            refreshPermissionAndFiles()
        }
    }

    private fun refreshGamepads() {
        val pads = DualShockInputMapper.inspectConnectedGamepads()
        controllerState.value = controllerState.value.copy(connectedGamepads = pads)
    }

    private fun refreshHardwareInfo() {
        nativeInfoState.value = NativeRuntimeBridge.inspectSystem()
        jitCpuInfoState.value = NativeRuntimeBridge.inspectJitAndCpu()
        vulkanInfoState.value = NativeRuntimeBridge.inspectVulkan()
        vulkanPs4CompatState.value = NativeRuntimeBridge.inspectVulkanPs4Compat()
        refreshGamepads()
    }

    private fun extractSelectedPkgMetadata() {
        val current = selectedPkgState.value ?: return
        val path = current.filePath
        if (path == null) {
            Toast.makeText(this, "Import PKG to /sdcard/PGPS4/pkg first to extract metadata", Toast.LENGTH_LONG).show()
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
                        Toast.makeText(this, "Extracted $count meta files to ${outDir.name}", Toast.LENGTH_LONG).show()
                    },
                    onFailure = { err ->
                        Toast.makeText(this, "Extract failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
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
                    onSuccess = { dst ->
                        Toast.makeText(this, "Staged to internal: ${dst.name}", Toast.LENGTH_SHORT).show()
                    },
                    onFailure = { err ->
                        Toast.makeText(this, "Stage failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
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
                runOnUiThread {
                    Toast.makeText(this, "RootFS clear failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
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
                    if (selectedPkgState.value?.name == current.name) {
                        selectedPkgState.value = null
                    }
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
                val currentVulkan = NativeRuntimeBridge.inspectVulkan()
                val currentPs4Vk = NativeRuntimeBridge.inspectVulkanPs4Compat()
                val pads = DualShockInputMapper.inspectConnectedGamepads()
                val msg = FexRuntimeManager.appendDiagnosticSnapshot(
                    rootDir,
                    currentState,
                    currentNative,
                    currentJitCpu,
                    currentVulkan,
                    currentPs4Vk,
                    selectedPkgState.value,
                    inspectedBinState.value,
                    pads.size
                )
                val refreshed = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
                runOnUiThread {
                    nativeInfoState.value = currentNative
                    jitCpuInfoState.value = currentJitCpu
                    vulkanInfoState.value = currentVulkan
                    vulkanPs4CompatState.value = currentPs4Vk
                    controllerState.value = controllerState.value.copy(connectedGamepads = pads)
                    runtimeState.value = refreshed
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Snapshot failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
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
                runOnUiThread {
                    Toast.makeText(this, "Clear failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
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
                runOnUiThread {
                    Toast.makeText(this, "Config sync failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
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
            val readOk = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            val writeOk = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            readOk && writeOk
        }
    }

    private fun refreshPermissionAndFiles() {
        val granted = hasStoragePermission()
        hasPermissionState.value = granted
        if (granted) {
            val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
            runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
            scanAndRefreshPkgs()
        } else {
            pkgItemsState.value = emptyList()
            unpackedGamesState.value = emptyList()
            selectedPkgState.value = null
            runtimeState.value = null
        }
    }

    private fun inspectDefaultPkgFiles(): List<PkgInfo> {
        val dir = File(Environment.getExternalStorageDirectory(), "PGPS4/pkg")
        if (!dir.exists()) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile }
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
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else ""
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val docChildId = if (idIdx >= 0) cursor.getString(idIdx) else null
                    if (name != null && docChildId != null && mime != DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (name.endsWith(".pkg", true)) {
                            val itemUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docChildId)
                            found.add(PkgInspector.inspectUri(contentResolver, itemUri, "[Folder] $name"))
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return found
    }

    private fun scanAndRefreshPkgs() {
        val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
        runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir, filesDir)
        val combined = (inspectDefaultPkgFiles() + inspectSelectedTreePkgFiles(selectedTreeUri))
            .distinctBy { it.name }
            .sortedBy { it.name.lowercase() }
        pkgItemsState.value = combined
        val currentSelectedName = selectedPkgState.value?.name
        selectedPkgState.value = if (currentSelectedName != null) {
            combined.find { it.name == currentSelectedName } ?: combined.firstOrNull()
        } else {
            combined.firstOrNull()
        }
        unpackedGamesState.value = Ps4ElfInspector.scanUnpackedGames(File(rootDir, "games"))
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
        } else {
            val needed = arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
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
                runOnUiThread {
                    Toast.makeText(this, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }
}

@Composable
private fun StoragePermissionGateScreen(
    onGrantClick: () -> Unit,
    onRecheckClick: () -> Unit
) {
    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp),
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
    nativeInfo: String,
    jitCpuInfo: String,
    vulkanInfo: String,
    vulkanPs4Compat: String,
    controllerState: DualShockState,
    pkgItems: List<PkgInfo>,
    selectedPkg: PkgInfo?,
    unpackedGames: List<Ps4BinaryInfo>,
    inspectedBin: Ps4BinaryInfo?,
    onSelectPkg: (PkgInfo) -> Unit,
    onSelectBin: (Ps4BinaryInfo) -> Unit,
    onPickElfClick: () -> Unit,
    onExtractPkgMeta: () -> Unit,
    onDeleteSelectedPkg: () -> Unit,
    onImportPkgClick: () -> Unit,
    onSelectFolderClick: () -> Unit,
    onPickFexBinClick: () -> Unit,
    onStageInternalClick: () -> Unit,
    onPickRootfsClick: () -> Unit,
    onClearRootfsClick: () -> Unit,
    onSyncConfigClick: () -> Unit,
    onProbeFexClick: (String?, String?, Boolean) -> Unit,
    onSnapshotClick: () -> Unit,
    onClearLogsClick: () -> Unit,
    onRefreshGamepads: () -> Unit,
    onRefreshAll: () -> Unit
) {
    var showConfigJson by remember { mutableStateOf(false) }
    var showStderrLog by remember { mutableStateOf(false) }
    var showPkgEntries by remember { mutableStateOf(false) }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = "PGPS4 (ARM64 + FEX)", style = MaterialTheme.typography.headlineSmall)
            Text(text = runtimeState?.statusLine() ?: "Checking runtime...", style = MaterialTheme.typography.bodySmall)
            Text(text = "Last Probe: ${runtimeState?.lastProbeSummary ?: "N/A"}", style = MaterialTheme.typography.bodySmall)

            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Button(onClick = { onChangeSection("games") }) {
                    Text("Games (${pkgItems.size + unpackedGames.size})")
                }
                Button(onClick = { onChangeSection("fex") }) { Text("FEX") }
                Button(onClick = { onChangeSection("gpu") }) { Text("GPU/Sys") }
                Button(onClick = { onChangeSection("pad") }) {
                    Text("Pad (${controllerState.connectedGamepads.size})")
                }
                Button(onClick = { onChangeSection("logs") }) { Text("Logs") }
            }

            when (activeSection) {
                "fex" -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(text = "FEX Dir: ${runtimeState?.fexDirPath ?: "/sdcard/PGPS4/runtime/fex"}", style = MaterialTheme.typography.bodySmall)
                        Text(text = "Readiness: ${runtimeState?.readinessDetail() ?: "N/A"}", style = MaterialTheme.typography.bodySmall)
                        Text(text = "Interpreter: ${runtimeState?.fexInterpreterHint ?: "N/A"}", style = MaterialTheme.typography.bodySmall)
                        Text(text = "SDCard Exec: ${runtimeState?.nativeExecCheck ?: "N/A"} | ${runtimeState?.sdcardNoExecInfo ?: ""}", style = MaterialTheme.typography.bodySmall)
                        Text(text = "Internal Exec: ${runtimeState?.internalExecCheck ?: "N/A"} | ${runtimeState?.internalNoExecInfo ?: ""}", style = MaterialTheme.typography.bodySmall)

                        val subdirs = runtimeState?.rootfsSubdirsPresent ?: emptyList()
                        Text(
                            text = "RootFS Subdirs: ${if (subdirs.isEmpty()) "None" else subdirs.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        val keyPaths = runtimeState?.rootfsKeyPathsPresent ?: emptyList()
                        Text(
                            text = "RootFS Key Paths: ${if (keyPaths.isEmpty()) "None" else keyPaths.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onPickFexBinClick) { Text("Load FEX") }
                            Button(onClick = onStageInternalClick) { Text("Stage Internal") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onPickRootfsClick) { Text("Load RootFS") }
                            Button(onClick = onClearRootfsClick) { Text("Clear RootFS") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onSyncConfigClick) { Text("Sync Cfg") }
                            Button(onClick = { showConfigJson = !showConfigJson }) {
                                Text(if (showConfigJson) "Hide Cfg" else "View Cfg")
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onProbeFexClick("--version", null, false) }) { Text("SD --ver") }
                            Button(onClick = { onProbeFexClick("--version", null, true) }) { Text("Int --ver") }
                            Button(onClick = { onProbeFexClick("--help", null, true) }) { Text("Int --help") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onProbeFexClick(null, null, true) }) { Text("Int Bare") }
                            Button(onClick = { onProbeFexClick("--rootfs", "/sdcard/PGPS4/runtime/fex/rootfs", true) }) {
                                Text("Int RootFS")
                            }
                        }
                        if (showConfigJson) {
                            Text(
                                text = runtimeState?.fexConfigContent ?: "Config unavailable",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }

                "gpu" -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(text = "Vulkan GPU", style = MaterialTheme.typography.titleMedium)
                        Text(text = vulkanInfo, style = MaterialTheme.typography.bodySmall)
                        Text(text = "PS4 GNM -> Vulkan Compatibility", style = MaterialTheme.typography.titleMedium)
                        Text(text = vulkanPs4Compat, style = MaterialTheme.typography.bodySmall)
                        Text(text = "JIT Memory & ARM64 ISA", style = MaterialTheme.typography.titleMedium)
                        Text(text = jitCpuInfo, style = MaterialTheme.typography.bodySmall)
                        Text(text = "Native OS & Memory", style = MaterialTheme.typography.titleMedium)
                        Text(text = nativeInfo, style = MaterialTheme.typography.bodySmall)
                        Text(
                            text = "ABIs: ${runtimeState?.supportedAbis?.joinToString(", ") ?: "N/A"}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Button(onClick = onRefreshAll) { Text("Re-Probe Hardware") }
                    }
                }

                "pad" -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(text = "DualShock 4 Input Mapper (Live)", style = MaterialTheme.typography.titleMedium)
                        Button(onClick = onRefreshGamepads) { Text("Scan Controllers") }
                        if (controllerState.connectedGamepads.isEmpty()) {
                            Text(text = "Koi physical gamepad connected nahi mila.", style = MaterialTheme.typography.bodySmall)
                        } else {
                            controllerState.connectedGamepads.forEach { pad ->
                                Text(text = "• $pad", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Text(
                            text = "Pressed: ${if (controllerState.pressedButtons.isEmpty()) "None" else controllerState.pressedButtons.joinToString(", ")}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(text = controllerState.sticksSummary(), style = MaterialTheme.typography.bodySmall)
                        Text(text = "Last Event: ${controllerState.lastEvent}", style = MaterialTheme.typography.bodySmall)
                    }
                }

                "logs" -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(text = "Log Dir: ${runtimeState?.fexDirPath ?: "/sdcard/PGPS4/runtime/fex"}/logs", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onSnapshotClick) { Text("Snapshot") }
                            Button(onClick = { showStderrLog = !showStderrLog }) {
                                Text(if (showStderrLog) "Probe Log" else "FEX_LOG")
                            }
                            Button(onClick = onClearLogsClick) { Text("Clear") }
                        }
                        Text(
                            text = if (showStderrLog) {
                                runtimeState?.fexStderrLogText ?: "fex_stderr.log empty."
                            } else {
                                runtimeState?.fullProbeLog ?: "No log available"
                            },
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                else -> {
                    Text(text = "PKG Source: $folderLabel", style = MaterialTheme.typography.bodySmall)
                    if (selectedPkg != null) {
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
                        Text(
                            text = "PKG [$stateTag]: $titleLine (${selectedPkg.formattedSize()})",
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (selectedPkg.contentId != null || verPart.isNotEmpty()) {
                            Text(
                                text = listOfNotNull(selectedPkg.contentId, verPart.ifEmpty { null }).joinToString(" • "),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    if (inspectedBin != null) {
                        val binLabel = inspectedBin.sfoTitle ?: inspectedBin.name
                        Text(
                            text = "ELF/SELF: $binLabel | ${inspectedBin.format} | ${inspectedBin.elfMachine}/${inspectedBin.elfType} | entry:${inspectedBin.entryPointHex} | ph:${inspectedBin.programHeaders} seg:${inspectedBin.selfSegments}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (inspectedBin.detectedModules.isNotEmpty()) {
                            Text(
                                text = "Modules(${inspectedBin.detectedModules.size}): ${inspectedBin.detectedModules.take(8).joinToString(", ")}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Button(onClick = onImportPkgClick) { Text("Import PKG") }
                        Button(onClick = onPickElfClick) { Text("Inspect ELF/SELF") }
                        Button(onClick = onSelectFolderClick) { Text("Folder") }
                        Button(onClick = onRefreshAll) { Text("Refresh") }
                        if (selectedPkg != null && selectedPkg.filePath != null) {
                            Button(onClick = onExtractPkgMeta) { Text("Extract Meta") }
                            Button(onClick = { showPkgEntries = !showPkgEntries }) {
                                Text(if (showPkgEntries) "Hide Table" else "Entries")
                            }
                            Button(onClick = onDeleteSelectedPkg) { Text("Delete") }
                        }
                    }

                    if (showPkgEntries && selectedPkg != null) {
                        if (selectedPkg.parsedEntries.isEmpty()) {
                            Text(text = "Koi parsed CNT entries nahi mili.", style = MaterialTheme.typography.bodySmall)
                        } else {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                items(selectedPkg.parsedEntries) { entry ->
                                    Text(
                                        text = "${entry.idHex()} ${entry.knownName} — off:0x${java.lang.Long.toHexString(entry.offset)} (${entry.size}B)",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    } else if (pkgItems.isEmpty() && unpackedGames.isEmpty()) {
                        Text(text = "Koi PKG ya /sdcard/PGPS4/games/<title>/eboot.bin nahi mila.")
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(unpackedGames) { bin ->
                                val titlePart = bin.sfoTitle ?: bin.sfoTitleId ?: bin.name
                                Text(
                                    text = "• [eboot] $titlePart (${bin.formattedSize()}) [${bin.format}, ${bin.elfMachine}/${bin.elfType}]",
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
