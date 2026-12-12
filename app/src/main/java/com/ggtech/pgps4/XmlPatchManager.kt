package com.ggtech.pgps4

import android.content.Context
import java.io.File

data class XmlPatchEntry(
    val index: Int,
    val name: String,
    val appVer: String,
    val isEnabled: Boolean
)

object XmlPatchManager {
    private const val ASSET_XML = "patches/God_of_War_III_Remastered.xml"
    private const val FILE_NAME = "God_of_War_III_Remastered.xml"

    private fun getMasterFile(context: Context): File {
        val dir = File(context.filesDir, "pgps4_patches").apply { mkdirs() }
        val file = File(dir, FILE_NAME)
        if (!file.exists() || file.length() < 100) {
            try {
                context.assets.open(ASSET_XML).use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (_: Exception) {}
        }
        return file
    }

    fun loadPatches(context: Context): List<XmlPatchEntry> {
        val file = getMasterFile(context)
        if (!file.exists()) return emptyList()
        val xml = file.readText(Charsets.UTF_8)
        val regex = Regex("""<Metadata\b([^>]*)>""")
        val list = mutableListOf<XmlPatchEntry>()
        regex.findAll(xml).forEachIndexed { idx, match ->
            val attrs = match.groupValues[1]
            val name = Regex("""Name="([^"]*)"""").find(attrs)?.groupValues?.get(1) ?: return@forEachIndexed
            val ver = Regex("""AppVer="([^"]*)"""").find(attrs)?.groupValues?.get(1) ?: ""
            val enabled = Regex("""isEnabled="(true|false)"""").find(attrs)?.groupValues?.get(1) == "true"
            list.add(XmlPatchEntry(idx, name, ver, enabled))
        }
        return list
    }

    fun setPatchEnabled(context: Context, patchName: String, enabled: Boolean): List<XmlPatchEntry> {
        val file = getMasterFile(context)
        if (!file.exists()) return emptyList()
        var xml = file.readText(Charsets.UTF_8)
        val escaped = Regex.escape(patchName)
        val tagRegex = Regex("""(<Metadata\b[^>]*Name="$escaped"[^>]*isEnabled=")(true|false)("[^>]*>)""")
        xml = tagRegex.replace(xml) { m -> "${m.groupValues[1]}$enabled${m.groupValues[3]}" }
        file.writeText(xml, Charsets.UTF_8)
        syncToRuntime(context, File(context.filesDir, "bachata_runtime"))
        return loadPatches(context)
    }

    fun applyRecommendedPreset(context: Context): List<XmlPatchEntry> {
        val enableSet = setOf(
            "Bug Fix - Texture Corruption Fix",
            "Bug Fix - Startup Black Screen",
            "Skip Intro",
            "Skip Any Video With X Button",
            "Resolution Patch - 720p",
            "Disable Motion Blur",
            "Disable Depth of Field"
        )
        val file = getMasterFile(context)
        if (!file.exists()) return emptyList()
        var xml = file.readText(Charsets.UTF_8)
        val tagRegex = Regex("""<Metadata\b([^>]*)>""")
        xml = tagRegex.replace(xml) { m ->
            val attrs = m.groupValues[1]
            val name = Regex("""Name="([^"]*)"""").find(attrs)?.groupValues?.get(1) ?: return@replace m.value
            val want = enableSet.contains(name)
            val updatedAttrs = Regex("""isEnabled="(true|false)"""").replace(attrs, """isEnabled="$want"""")
            "<Metadata$updatedAttrs>"
        }
        file.writeText(xml, Charsets.UTF_8)
        syncToRuntime(context, File(context.filesDir, "bachata_runtime"))
        return loadPatches(context)
    }

    fun syncToRuntime(context: Context, runtimeRoot: File) {
        val src = getMasterFile(context)
        if (!src.exists()) return
        val targets = listOf(
            File(runtimeRoot, "patches/shadPS4/$FILE_NAME"),
            File(runtimeRoot, "user/patches/shadPS4/$FILE_NAME"),
            File(runtimeRoot, "patches/GoldHEN/$FILE_NAME"),
            File(runtimeRoot, "user/patches/GoldHEN/$FILE_NAME"),
            File(runtimeRoot, "patches/$FILE_NAME")
        )
        for (dst in targets) {
            try {
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
            } catch (_: Exception) {}
        }
    }

    fun importCustomXml(context: Context, inputBytes: ByteArray, rawName: String): Result<List<XmlPatchEntry>> = runCatching {
        if (inputBytes.size < 32) throw IllegalStateException("XML file is empty or too small")
        val text = inputBytes.toString(Charsets.UTF_8)
        if (!text.contains("<Metadata") && !text.contains("<Patch")) {
            throw IllegalStateException("Not a valid PS4 XML patch file")
        }
        val file = getMasterFile(context)
        file.writeBytes(inputBytes)
        syncToRuntime(context, File(context.filesDir, "bachata_runtime"))
        loadPatches(context)
    }

    fun installGameUpdateZip(context: Context, zipBytes: ByteArray, rawName: String): Result<String> = runCatching {
        if (zipBytes.size < 64) throw IllegalStateException("Invalid ZIP archive")
        val titleMatch = Regex("""(CUSA\d{5})""").find(rawName)
        val titleId = titleMatch?.groupValues?.get(1) ?: "CUSA01715"
        val patchDirName = "$titleId-patch"

        val candidateRoots = mutableListOf<File>()
        val docsDir = File("/storage/emulated/0/Documents")
        if (docsDir.exists()) {
            candidateRoots.add(File(docsDir, patchDirName))
            docsDir.listFiles()?.filter { it.isDirectory && it.name.startsWith(titleId, ignoreCase = true) && !it.name.endsWith("-patch", ignoreCase = true) }?.forEach { gDir ->
                val sibling = File(gDir.parentFile, patchDirName)
                if (sibling !in candidateRoots) candidateRoots.add(sibling)
            }
        }
        val targetDir = candidateRoots.firstOrNull() ?: File(docsDir, patchDirName)
        targetDir.mkdirs()

        var extractedCount = 0
        java.util.zip.ZipInputStream(java.io.BufferedInputStream(java.io.ByteArrayInputStream(zipBytes))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                var cleanName = entry.name.removePrefix("./").removePrefix("/")
                // Strip leading CUSAxxxxx-patch/ or CUSAxxxxx/ if wrapped inside zip
                for (prefix in listOf("$patchDirName/", "${patchDirName.lowercase()}/", "$titleId/")) {
                    if (cleanName.startsWith(prefix, ignoreCase = true)) {
                        cleanName = cleanName.substring(prefix.length)
                        break
                    }
                }
                if (!entry.isDirectory && cleanName.isNotBlank() && !cleanName.contains("..")) {
                    val outFile = File(targetDir, cleanName)
                    outFile.parentFile?.mkdirs()
                    java.io.FileOutputStream(outFile).use { fos -> zis.copyTo(fos, 65536) }
                    extractedCount++
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        if (extractedCount == 0) {
            throw IllegalStateException("No files extracted from $rawName")
        }
        "Installed $extractedCount files -> ${targetDir.absolutePath}"
    }

    fun getInstalledUpdateStatus(titleId: String = "CUSA01715"): String {
        val patchDir = File("/storage/emulated/0/Documents/$titleId-patch")
        if (!patchDir.exists() || !patchDir.isDirectory) return "$titleId-patch: Not Installed"
        val hasEboot = File(patchDir, "eboot.bin").exists()
        val count = patchDir.walkTopDown().count { it.isFile }
        return "$titleId-patch: Installed ($count files${if (hasEboot) ", eboot.bin ready" else ""})"
    }

}
