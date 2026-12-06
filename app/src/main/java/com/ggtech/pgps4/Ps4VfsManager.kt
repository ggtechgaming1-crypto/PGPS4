package com.ggtech.pgps4

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

data class Ps4VfsState(
    val vfsRootPath: String,
    val commonLibCount: Int,
    val privLibCount: Int,
    val savedataCount: Int,
    val installedModules: List<String>
) {
    fun summaryLine(): String {
        return "VFS: common:${commonLibCount} | priv:${privLibCount} | saves:${savedataCount}"
    }
}

object Ps4VfsManager {

    fun ensureAndInspect(pgps4Root: File): Ps4VfsState {
        val vfsRoot = File(pgps4Root, "vfs")
        val commonLib = File(vfsRoot, "system/common/lib")
        val privLib = File(vfsRoot, "system/priv/lib")
        val savedata = File(vfsRoot, "user/home/10000000/savedata")
        val app0 = File(vfsRoot, "app0")
        val dev = File(vfsRoot, "dev")

        if (!commonLib.exists()) commonLib.mkdirs()
        if (!privLib.exists()) privLib.mkdirs()
        if (!savedata.exists()) savedata.mkdirs()
        if (!app0.exists()) app0.mkdirs()
        if (!dev.exists()) dev.mkdirs()

        val commonFiles = commonLib.listFiles()?.filter { it.isFile }?.map { it.name } ?: emptyList()
        val privFiles = privLib.listFiles()?.filter { it.isFile }?.map { it.name } ?: emptyList()
        val saveEntries = savedata.listFiles()?.size ?: 0
        val allMods = (commonFiles + privFiles).distinct().sortedBy { it.lowercase() }

        return Ps4VfsState(
            vfsRootPath = vfsRoot.absolutePath,
            commonLibCount = commonFiles.size,
            privLibCount = privFiles.size,
            savedataCount = saveEntries,
            installedModules = allMods
        )
    }

    fun importSprxModule(resolver: ContentResolver, uri: Uri, pgps4Root: File): Result<File> {
        return try {
            val commonLib = File(pgps4Root, "vfs/system/common/lib")
            if (!commonLib.exists()) commonLib.mkdirs()

            val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            } ?: "module_${System.currentTimeMillis()}.sprx"

            val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val target = File(commonLib, safeName)
            resolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: return Result.failure(IllegalStateException("Cannot open selected module stream"))
            Result.success(target)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun matchBinaryImports(detectedModules: List<String>, installedModules: List<String>): String {
        if (detectedModules.isEmpty()) return "No .sprx imports to match"
        val installedLower = installedModules.map { it.lowercase() }.toSet()
        var matched = 0
        for (mod in detectedModules) {
            if (installedLower.contains(mod.lowercase())) {
                matched++
            }
        }
        val missing = detectedModules.size - matched
        return "LLE Found:$matched | Needs HLE/Dump:$missing"
    }
}
