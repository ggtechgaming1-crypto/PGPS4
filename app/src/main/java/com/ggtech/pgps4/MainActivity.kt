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
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
    private var pkgItemsState = mutableStateOf<List<PkgInfo>>(emptyList())
    private var selectedPkgState = mutableStateOf<PkgInfo?>(null)
    private var selectedFolderLabelState = mutableStateOf("Default: /sdcard/PGPS4/pkg")
    private var runtimeState = mutableStateOf<FexRuntimeState?>(null)
    private var nativeInfoState = mutableStateOf("Native:Pending")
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
                    runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir)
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
                    runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir)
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
        nativeInfoState.value = NativeRuntimeBridge.inspectSystem()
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
                        folderLabel = selectedFolderLabelState.value,
                        runtimeState = runtimeState.value,
                        nativeInfo = nativeInfoState.value,
                        pkgItems = pkgItemsState.value,
                        selectedPkg = selectedPkgState.value,
                        onSelectPkg = { pkg -> selectedPkgState.value = pkg },
                        onDeleteSelectedPkg = { deleteSelectedPkgFile() },
                        onImportPkgClick = { pkgPickerLauncher.launch(arrayOf("*/*")) },
                        onSelectFolderClick = { gameFolderLauncher.launch(null) },
                        onPickFexBinClick = { fexBinPickerLauncher.launch(arrayOf("*/*")) },
                        onPickRootfsClick = { rootfsFolderLauncher.launch(null) },
                        onClearRootfsClick = { clearRootfsFolder() },
                        onSyncConfigClick = { syncFexConfig() },
                        onProbeFexClick = { flag, extra -> runFexDiagnosticProbe(flag, extra) },
                        onSnapshotClick = { writeDiagnosticSnapshot() },
                        onClearLogsClick = { clearProbeLogs() },
                        onRefreshPkgs = { scanAndRefreshPkgs() }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        nativeInfoState.value = NativeRuntimeBridge.inspectSystem()
        refreshPermissionAndFiles()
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

    private fun clearRootfsFolder() {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            try {
                val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
                val removed = FexRuntimeManager.clearRootfsContents(rootDir)
                val updated = FexRuntimeManager.ensureAndInspect(rootDir)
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
                val currentState = FexRuntimeManager.ensureAndInspect(rootDir)
                val currentNative = NativeRuntimeBridge.inspectSystem()
                val msg = FexRuntimeManager.appendDiagnosticSnapshot(
                    rootDir,
                    currentState,
                    currentNative,
                    selectedPkgState.value
                )
                val refreshed = FexRuntimeManager.ensureAndInspect(rootDir)
                runOnUiThread {
                    nativeInfoState.value = currentNative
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
                val updated = FexRuntimeManager.ensureAndInspect(rootDir)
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
                val updated = FexRuntimeManager.ensureAndInspect(rootDir)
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

    private fun runFexDiagnosticProbe(argFlag: String?, extraArg: String? = null) {
        if (!hasStoragePermission()) {
            requestStoragePermission()
            return
        }
        Thread {
            val rootDir = File(Environment.getExternalStorageDirectory(), "PGPS4")
            val summary = FexRuntimeManager.runFexProbe(rootDir, argFlag, extraArg)
            val nativeNow = NativeRuntimeBridge.inspectSystem()
            runOnUiThread {
                nativeInfoState.value = nativeNow
                runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir)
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
            runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir)
            scanAndRefreshPkgs()
        } else {
            pkgItemsState.value = emptyList()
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
        nativeInfoState.value = NativeRuntimeBridge.inspectSystem()
        runtimeState.value = FexRuntimeManager.ensureAndInspect(rootDir)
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
                Button(onClick = onGrantClick) {
                    Text("Allow Storage")
                }
                Button(onClick = onRecheckClick) {
                    Text("Check Again")
                }
            }
        }
    }
}

@Composable
private fun Pgps4HomeScreen(
    folderLabel: String,
    runtimeState: FexRuntimeState?,
    nativeInfo: String,
    pkgItems: List<PkgInfo>,
    selectedPkg: PkgInfo?,
    onSelectPkg: (PkgInfo) -> Unit,
    onDeleteSelectedPkg: () -> Unit,
    onImportPkgClick: () -> Unit,
    onSelectFolderClick: () -> Unit,
    onPickFexBinClick: () -> Unit,
    onPickRootfsClick: () -> Unit,
    onClearRootfsClick: () -> Unit,
    onSyncConfigClick: () -> Unit,
    onProbeFexClick: (String?, String?) -> Unit,
    onSnapshotClick: () -> Unit,
    onClearLogsClick: () -> Unit,
    onRefreshPkgs: () -> Unit
) {
    var activeSection by remember { mutableStateOf("games") }
    var showConfigJson by remember { mutableStateOf(false) }
    var showStderrLog by remember { mutableStateOf(false) }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(text = "PGPS4 (ARM64 + FEX)", style = MaterialTheme.typography.headlineMedium)
            Text(text = runtimeState?.statusLine() ?: "Checking runtime...")
            Text(text = nativeInfo, style = MaterialTheme.typography.bodySmall)
            Text(text = "Last Probe: ${runtimeState?.lastProbeSummary ?: "N/A"}", style = MaterialTheme.typography.bodySmall)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { activeSection = "games" }) {
                    Text("Games (${pkgItems.size})")
                }
                Button(onClick = { activeSection = "fex" }) {
                    Text("ARM64+FEX")
                }
                Button(onClick = { activeSection = "logs" }) {
                    Text("Native & Logs")
                }
            }

            when (activeSection) {
                "fex" -> {
                    Text(text = "FEX Dir: ${runtimeState?.fexDirPath ?: "/sdcard/PGPS4/runtime/fex"}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        text = "Readiness: ${runtimeState?.readinessDetail() ?: "N/A"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "Interpreter: ${runtimeState?.fexInterpreterHint ?: "N/A"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "Exec Check: ${runtimeState?.nativeExecCheck ?: "N/A"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    val subdirs = runtimeState?.rootfsSubdirsPresent ?: emptyList()
                    Text(
                        text = "RootFS Subdirs: ${if (subdirs.isEmpty()) "None detected" else subdirs.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    val keyPaths = runtimeState?.rootfsKeyPathsPresent ?: emptyList()
                    Text(
                        text = "RootFS Key Paths: ${if (keyPaths.isEmpty()) "None detected" else keyPaths.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (selectedPkg != null) {
                        Text(
                            text = "Target PKG: ${selectedPkg.name}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onPickFexBinClick) {
                            Text("Load FEXLoader")
                        }
                        Button(onClick = onPickRootfsClick) {
                            Text("Load RootFS")
                        }
                        Button(onClick = onClearRootfsClick) {
                            Text("Clear RootFS")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onSyncConfigClick) {
                            Text("Sync Config")
                        }
                        Button(onClick = { showConfigJson = !showConfigJson }) {
                            Text(if (showConfigJson) "Hide Cfg" else "View Cfg")
                        }
                        Button(onClick = { onProbeFexClick("--version", null) }) {
                            Text("Probe --ver")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onProbeFexClick("--help", null) }) {
                            Text("Probe --help")
                        }
                        Button(onClick = { onProbeFexClick(null, null) }) {
                            Text("Run Bare")
                        }
                        Button(
                            onClick = {
                                onProbeFexClick("--rootfs", "/sdcard/PGPS4/runtime/fex/rootfs")
                            }
                        ) {
                            Text("Probe RootFS")
                        }
                    }
                    if (selectedPkg != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val cleanTarget = selectedPkg.name.removePrefix("[Folder] ")
                                    onProbeFexClick("--rootfs", "/sdcard/PGPS4/pkg/$cleanTarget")
                                }
                            ) {
                                Text("Probe Target")
                            }
                        }
                    }
                    if (showConfigJson) {
                        Text(
                            text = runtimeState?.fexConfigContent ?: "Config unavailable",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                "logs" -> {
                    Text(text = "Log Dir: ${runtimeState?.fexDirPath ?: "/sdcard/PGPS4/runtime/fex"}/logs", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onSnapshotClick) {
                            Text("Snapshot")
                        }
                        Button(onClick = { showStderrLog = !showStderrLog }) {
                            Text(if (showStderrLog) "Probe Log" else "FEX_LOG")
                        }
                        Button(onClick = onClearLogsClick) {
                            Text("Clear Logs")
                        }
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

                else -> {
                    Text(text = "Source: $folderLabel", style = MaterialTheme.typography.bodySmall)
                    if (selectedPkg != null) {
                        val titlePart = selectedPkg.detectedTitleId ?: "No CUSA ID in header"
                        val boundsTag = if (selectedPkg.tableOffsetInBounds) "off:OK" else "off:OOB"
                        val stateTag = when {
                            selectedPkg.sizeBytes <= 0L -> "Empty(0B)"
                            selectedPkg.isTruncatedHeader -> "Truncated(<4B)"
                            selectedPkg.isCntPkg -> "Valid CNT ($boundsTag)"
                            else -> "Non-CNT"
                        }
                        Text(
                            text = "Selected [$stateTag]: ${selectedPkg.name} (${selectedPkg.formattedSize()}, ${selectedPkg.magicHex}, $titlePart)",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onImportPkgClick) {
                            Text("Import PKG")
                        }
                        Button(onClick = onSelectFolderClick) {
                            Text("Game Folder")
                        }
                        Button(onClick = onRefreshPkgs) {
                            Text("Refresh")
                        }
                    }
                    if (selectedPkg != null && !selectedPkg.name.startsWith("[Folder] ")) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onDeleteSelectedPkg) {
                                Text("Delete Selected")
                            }
                        }
                    }

                    if (pkgItems.isEmpty()) {
                        Text(text = "Koi PKG file nahi mili.")
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(pkgItems) { pkg ->
                                val idPart = pkg.detectedTitleId?.let { " | $it" } ?: ""
                                val activeMark = if (selectedPkg?.name == pkg.name) "[Selected] " else ""
                                val boundsTag = if (pkg.tableOffsetInBounds) "in-bounds" else "out-of-range"
                                val headerLabel = when {
                                    pkg.sizeBytes <= 0L -> "Empty File$idPart"
                                    pkg.isTruncatedHeader -> "Truncated(<4B)$idPart"
                                    pkg.isCntPkg -> "Valid PKG (v${pkg.headerVersion}, flg:0x${Integer.toHexString(pkg.headerFlags)}, e:${pkg.entryCount}, off:0x${java.lang.Long.toHexString(pkg.tableOffset)} [$boundsTag]$idPart)"
                                    else -> "Non-CNT (${pkg.magicHex}$idPart)"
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
