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
}
