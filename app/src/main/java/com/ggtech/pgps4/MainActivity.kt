package com.ggtech.pgps4

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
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

    private var pkgFilesState = mutableStateOf(listPkgFiles())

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestStoragePermissionOnLaunch()
        pkgFilesState.value = listPkgFiles()

        setContent {
            MaterialTheme {
                Pgps4HomeScreen(
                    pkgFiles = pkgFilesState.value,
                    onRefreshPkgs = { pkgFilesState.value = listPkgFiles() },
                    onImportPkgClick = { pkgPickerLauncher.launch(arrayOf("*/*")) }
                )
            }
        }
    }

    private fun listPkgFiles(): List<String> {
        val dir = File(Environment.getExternalStorageDirectory(), "PGPS4/pkg")
        if (!dir.exists()) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile }
            ?.sortedBy { it.name.lowercase() }
            ?.map { it.name }
            ?: emptyList()
    }

    private fun requestStoragePermissionOnLaunch() {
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
                    pkgFilesState.value = listPkgFiles()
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
private fun Pgps4HomeScreen(
    pkgFiles: List<String>,
    onRefreshPkgs: () -> Unit,
    onImportPkgClick: () -> Unit
) {
    var statusMessage by remember { mutableStateOf("Runtime: ARM64 + FEX (Inbuilt Default)") }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(text = "PGPS4", style = MaterialTheme.typography.headlineMedium)
            Text(text = statusMessage)
            Text(text = "PKG Folder: /sdcard/PGPS4/pkg")

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onImportPkgClick) {
                    Text("Import PKG")
                }
                Button(onClick = {
                    statusMessage = "Runtime: ARM64 + FEX Ready"
                    onRefreshPkgs()
                }) {
                    Text("Refresh")
                }
            }

            Text(text = "Imported PKGs (${pkgFiles.size}):", style = MaterialTheme.typography.titleMedium)

            if (pkgFiles.isEmpty()) {
                Text(text = "Koi PKG file nahi mili.")
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(pkgFiles) { fileName ->
                        Text(text = "• $fileName")
                    }
                }
            }
        }
    }
}
