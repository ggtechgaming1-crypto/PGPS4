package com.ggtech.pgps4

import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import java.io.File

data class FexRuntimeState(
    val supportedAbis: List<String>,
    val isArm64Device: Boolean,
    val pkgDirReady: Boolean,
    val fexConfigReady: Boolean,
    val fexBinaryPresent: Boolean,
    val fexBinaryExecutable: Boolean,
    val rootfsPresent: Boolean,
    val rootfsEntryCount: Int,
    val fexDirPath: String
) {
    fun statusLine(): String {
        val abi = if (isArm64Device) "ARM64:OK" else "ARM64:NO"
        val cfg = if (fexConfigReady) "Cfg:OK" else "Cfg:Missing"
        val bin = when {
            !fexBinaryPresent -> "FEX-Bin:Missing"
            fexBinaryExecutable -> "FEX-Bin:OK(+x)"
            else -> "FEX-Bin:NoExec"
        }
        val rfs = if (rootfsPresent) "RootFS:OK($rootfsEntryCount)" else "RootFS:Missing"
        return "$abi | $cfg | $bin | $rfs"
    }
}

object FexRuntimeManager {

    private const val DEFAULT_FEX_CONFIG = """{
  "arch": "arm64",
  "backend": "fex",
  "pkg_dir": "/sdcard/PGPS4/pkg",
  "rootfs_dir": "/sdcard/PGPS4/runtime/fex/rootfs",
  "fex_binary": "/sdcard/PGPS4/runtime/fex/bin/FEXLoader",
  "log_dir": "/sdcard/PGPS4/runtime/fex/logs"
}
"""

    fun ensureAndInspect(pgps4Root: File): FexRuntimeState {
        val pkgDir = File(pgps4Root, "pkg")
        val fexRoot = File(pgps4Root, "runtime/fex")
        val binDir = File(fexRoot, "bin")
        val rootfsDir = File(fexRoot, "rootfs")
        val configDir = File(fexRoot, "config")
        val logsDir = File(fexRoot, "logs")

        if (!pkgDir.exists()) pkgDir.mkdirs()
        if (!binDir.exists()) binDir.mkdirs()
        if (!rootfsDir.exists()) rootfsDir.mkdirs()
        if (!configDir.exists()) configDir.mkdirs()
        if (!logsDir.exists()) logsDir.mkdirs()

        val configFile = File(configDir, "fex_default.json")
        if (!configFile.exists()) {
            try {
                configFile.writeText(DEFAULT_FEX_CONFIG)
            } catch (_: Exception) {
            }
        }

        val fexBinary = File(binDir, "FEXLoader")
        if (fexBinary.exists() && !fexBinary.canExecute()) {
            try {
                fexBinary.setExecutable(true, false)
            } catch (_: Exception) {
            }
        }

        val rootfsEntries = rootfsDir.listFiles()?.size ?: 0
        val abis = Build.SUPPORTED_ABIS?.toList() ?: emptyList()

        return FexRuntimeState(
            supportedAbis = abis,
            isArm64Device = abis.contains("arm64-v8a"),
            pkgDirReady = pkgDir.exists() && pkgDir.isDirectory,
            fexConfigReady = configFile.exists() && configFile.length() > 0L,
            fexBinaryPresent = fexBinary.exists() && fexBinary.isFile && fexBinary.length() > 0L,
            fexBinaryExecutable = fexBinary.exists() && fexBinary.canExecute(),
            rootfsPresent = rootfsEntries > 0,
            rootfsEntryCount = rootfsEntries,
            fexDirPath = fexRoot.absolutePath
        )
    }

    fun installFexBinary(resolver: ContentResolver, uri: Uri, pgps4Root: File): Result<File> {
        return try {
            val binDir = File(pgps4Root, "runtime/fex/bin")
            if (!binDir.exists()) binDir.mkdirs()
            val target = File(binDir, "FEXLoader")
            resolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: return Result.failure(IllegalStateException("Cannot open selected binary stream"))
            target.setExecutable(true, false)
            Result.success(target)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun copyTreeToRootfs(resolver: ContentResolver, treeUri: Uri, pgps4Root: File): Result<Int> {
        return try {
            val rootfsDir = File(pgps4Root, "runtime/fex/rootfs")
            if (!rootfsDir.exists()) rootfsDir.mkdirs()
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val copied = copyDirectoryRecursive(resolver, treeUri, rootDocId, rootfsDir)
            Result.success(copied)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun copyDirectoryRecursive(
        resolver: ContentResolver,
        treeUri: Uri,
        docId: String,
        targetDir: File
    ): Int {
        var count = 0
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        resolver.query(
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
                val childId = if (idIdx >= 0) cursor.getString(idIdx) else continue
                val name = if (nameIdx >= 0) cursor.getString(nameIdx) else continue
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else ""
                val safeName = name.replace(Regex("[/\\\\]"), "_")
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    val subDir = File(targetDir, safeName)
                    if (!subDir.exists()) subDir.mkdirs()
                    count += copyDirectoryRecursive(resolver, treeUri, childId, subDir)
                } else {
                    val outFile = File(targetDir, safeName)
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    resolver.openInputStream(docUri)?.use { input ->
                        outFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    count += 1
                }
            }
        }
        return count
    }
}
