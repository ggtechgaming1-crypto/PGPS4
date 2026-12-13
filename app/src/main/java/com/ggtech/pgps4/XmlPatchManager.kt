package com.ggtech.pgps4

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

data class XmlPatchEntry(
    val index: Int,
    val name: String,
    val appVer: String,
    val isEnabled: Boolean,
    val id: String = "",
    val author: String = "",
    val category: String = "",
    val isOfficial: Boolean = false
)

data class PatchGameSummary(
    val titleId: String,
    val title: String,
    val patchCount: Int,
    val versions: List<String>,
    val isInstalledOnDevice: Boolean = false,
    val isCustomOnly: Boolean = false
)

data class PatchPresetOption(
    val id: String,
    val name: String,
    val description: String,
    val patchIds: List<String>
)

data class BootPatchSessionResult(
    val sessionPath: String?,
    val enabledCount: Int,
    val detectedAppVer: String,
    val logs: List<String>
)

object XmlPatchManager {
    private const val ASSET_FALLBACK_XML = "patches/God_of_War_III_Remastered.xml"
    private const val FALLBACK_FILE_NAME = "God_of_War_III_Remastered.xml"
    private const val ASSET_REPO_ROOT = "patches/repository/bachata-official"
    private const val PREFS_NAME = "pgps4_patch_sessions_v1"
    private const val DEFAULT_TITLE_ID = "CUSA01715"

    private val heavyEffectKeywords = listOf(
        "motion blur", "bloom", "depth of field", "dof", "fog",
        "reflection", "ssao", "ambient occlusion", "soft particle",
        "dynamic shadow", "half-res shadow", "half res shadow",
        "disable shadow", "chromatic aberration", "film grain",
        "lens flare", "volumetric", "skip intro", "skip any video"
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun getBachataRoot(context: Context): File =
        File(context.filesDir, "bachata_runtime").apply { mkdirs() }

    private fun getRepoDir(runtimeRoot: File): File =
        File(runtimeRoot, "patches/repository/bachata-official")

    private fun getCustomDir(context: Context): File =
        File(context.filesDir, "pgps4_patches/custom").apply { mkdirs() }

    private fun getLegacyFallbackFile(context: Context): File {
        val dir = File(context.filesDir, "pgps4_patches").apply { mkdirs() }
        val file = File(dir, FALLBACK_FILE_NAME)
        if (!file.exists() || file.length() < 100) {
            try {
                context.assets.open(ASSET_FALLBACK_XML).use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (_: Exception) {}
        }
        return file
    }

    private fun normalizeTitleId(raw: String?): String {
        val m = Regex("""CUSA\d{5}""", RegexOption.IGNORE_CASE).find(raw.orEmpty())
        return m?.value?.uppercase() ?: DEFAULT_TITLE_ID
    }

    // Seed official 180-game patch repository from APK assets into runtimeRoot/patches/repository/bachata-official
    fun ensureOfficialRepoSeeded(context: Context, runtimeRoot: File = getBachataRoot(context)): File? {
        val dstRepo = getRepoDir(runtimeRoot)
        val dstManifest = File(dstRepo, "manifest-v1.json")
        val marker = File(dstRepo, ".pgps4_seed_rev")

        val assetRev = try {
            val txt = context.assets.open("$ASSET_REPO_ROOT/manifest-v1.json").bufferedReader().use { it.readText() }
            JSONObject(txt).optString("revision", "1")
        } catch (_: Throwable) {
            return if (dstManifest.exists()) dstRepo else null
        }

        if (dstManifest.exists() && marker.exists() && marker.readText().trim() == assetRev) {
            return dstRepo
        }

        try {
            copyAssetTree(context, ASSET_REPO_ROOT, dstRepo)
            if (dstManifest.exists()) {
                marker.writeText(assetRev)
                return dstRepo
            }
        } catch (_: Throwable) {}
        return if (dstManifest.exists()) dstRepo else null
    }

    private fun copyAssetTree(context: Context, assetPath: String, dst: File) {
        val children = context.assets.list(assetPath)
        if (children.isNullOrEmpty()) {
            dst.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                FileOutputStream(dst).use { output -> input.copyTo(output, 32768) }
            }
        } else {
            dst.mkdirs()
            for (child in children) {
                copyAssetTree(context, "$assetPath/$child", File(dst, child))
            }
        }
    }

    private fun loadManifest(context: Context, runtimeRoot: File = getBachataRoot(context)): JSONObject? {
        val repoDir = ensureOfficialRepoSeeded(context, runtimeRoot) ?: return null
        val mfFile = File(repoDir, "manifest-v1.json")
        if (!mfFile.exists()) return null
        return try {
            JSONObject(mfFile.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            null
        }
    }

    private fun findInstalledTitleIds(): Set<String> {
        val found = mutableSetOf<String>()
        val roots = listOf(
            File("/storage/emulated/0/PGPS4/games"),
            File("/storage/emulated/0/PGPS4/extracted"),
            File("/storage/emulated/0/Documents"),
            File("/sdcard/PGPS4/games"),
            File("/sdcard/PGPS4/extracted")
        )
        val regex = Regex("""CUSA\d{5}""", RegexOption.IGNORE_CASE)
        for (r in roots) {
            if (!r.exists() || !r.isDirectory) continue
            r.listFiles()?.forEach { f ->
                val m = regex.find(f.name)
                if (m != null) found.add(m.value.uppercase())
            }
        }
        return found
    }

    fun getSelectedTitleId(context: Context): String {
        return prefs(context).getString("selected_title_id", DEFAULT_TITLE_ID) ?: DEFAULT_TITLE_ID
    }

    fun setSelectedTitleId(context: Context, titleId: String) {
        prefs(context).edit().putString("selected_title_id", normalizeTitleId(titleId)).apply()
    }

    fun listAvailableGames(context: Context): List<PatchGameSummary> {
        val installed = findInstalledTitleIds()
        val result = linkedMapOf<String, PatchGameSummary>()

        val mf = loadManifest(context)
        val gamesObj = mf?.optJSONObject("games")
        if (gamesObj != null) {
            val keys = gamesObj.keys()
            while (keys.hasNext()) {
                val tid = keys.next().uppercase()
                val g = gamesObj.optJSONObject(tid) ?: continue
                val title = g.optString("title", tid)
                val patchesArr = g.optJSONArray("patches")
                val versionsArr = g.optJSONArray("versions")
                val versions = mutableListOf<String>()
                if (versionsArr != null) {
                    for (i in 0 until versionsArr.length()) versions.add(versionsArr.optString(i))
                }
                result[tid] = PatchGameSummary(
                    titleId = tid,
                    title = title,
                    patchCount = patchesArr?.length() ?: 0,
                    versions = versions,
                    isInstalledOnDevice = tid in installed,
                    isCustomOnly = false
                )
            }
        }

        // Also include any custom imported XML games not in official repo
        getCustomDir(context).listFiles { f -> f.isFile && f.name.endsWith(".xml", true) }?.forEach { f ->
            val tid = normalizeTitleId(f.nameWithoutExtension)
            if (tid !in result) {
                val xml = runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
                val title = Regex("""Title="([^"]+)"""").find(xml)?.groupValues?.get(1) ?: tid
                val cnt = Regex("""<Metadata\b""").findAll(xml).count()
                result[tid] = PatchGameSummary(
                    titleId = tid,
                    title = "$title (Custom XML)",
                    patchCount = cnt,
                    versions = emptyList(),
                    isInstalledOnDevice = tid in installed,
                    isCustomOnly = true
                )
            }
        }

        if (result.isEmpty()) {
            result[DEFAULT_TITLE_ID] = PatchGameSummary(
                titleId = DEFAULT_TITLE_ID,
                title = "God of War III Remastered",
                patchCount = loadLegacyXmlEntries(getLegacyFallbackFile(context)).size,
                versions = listOf("01.02"),
                isInstalledOnDevice = DEFAULT_TITLE_ID in installed,
                isCustomOnly = true
            )
        }

        return result.values.sortedWith(
            compareByDescending<PatchGameSummary> { it.isInstalledOnDevice }
                .thenByDescending { it.titleId == DEFAULT_TITLE_ID || it.titleId == "CUSA01623" }
                .thenBy { it.title.lowercase() }
        )
    }

    private fun getEnabledIds(context: Context, titleId: String): MutableSet<String> {
        val raw = prefs(context).getStringSet("enabled_${titleId.uppercase()}", emptySet()) ?: emptySet()
        return raw.toMutableSet()
    }

    private fun saveEnabledIds(context: Context, titleId: String, ids: Set<String>) {
        prefs(context).edit().putStringSet("enabled_${titleId.uppercase()}", ids.toSet()).apply()
    }

    private fun hasCustomXmlFor(context: Context, titleId: String): File? {
        val f = File(getCustomDir(context), "${titleId.uppercase()}.xml")
        return if (f.exists() && f.length() >= 32) f else null
    }

    fun isUsingCustomXml(context: Context, titleId: String): Boolean =
        hasCustomXmlFor(context, titleId) != null

    fun clearCustomXml(context: Context, titleId: String) {
        hasCustomXmlFor(context, titleId)?.delete()
        syncToRuntime(context, getBachataRoot(context))
    }

    // Legacy no-arg overload kept for compatibility
    fun loadPatches(context: Context): List<XmlPatchEntry> =
        loadPatchesForGame(context, getSelectedTitleId(context))

    fun loadPatchesForGame(context: Context, titleId: String): List<XmlPatchEntry> {
        val tid = normalizeTitleId(titleId)
        val customFile = hasCustomXmlFor(context, tid)
        if (customFile != null) {
            return loadLegacyXmlEntries(customFile)
        }

        val mf = loadManifest(context)
        val gameObj = mf?.optJSONObject("games")?.optJSONObject(tid)
        if (gameObj != null) {
            val enabled = getEnabledIds(context, tid)
            val arr = gameObj.optJSONArray("patches") ?: JSONArray()
            val list = mutableListOf<XmlPatchEntry>()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val id = p.optString("id")
                val name = p.optString("name", id)
                val author = p.optString("author", "")
                val category = p.optString("category", "")
                val versArr = p.optJSONArray("app_versions")
                val verStr = buildString {
                    if (versArr != null) {
                        for (v in 0 until versArr.length()) {
                            if (v > 0) append(", ")
                            append(versArr.optString(v))
                        }
                    }
                }.ifBlank { p.optJSONObject("xml_selector")?.optString("app_ver", "") ?: "" }
                list.add(
                    XmlPatchEntry(
                        index = i,
                        name = name,
                        appVer = verStr,
                        isEnabled = id in enabled,
                        id = id,
                        author = author,
                        category = category,
                        isOfficial = true
                    )
                )
            }
            return list
        }

        return loadLegacyXmlEntries(getLegacyFallbackFile(context))
    }

    fun loadPresetsForGame(context: Context, titleId: String): List<PatchPresetOption> {
        val tid = normalizeTitleId(titleId)
        val repoDir = ensureOfficialRepoSeeded(context) ?: return emptyList()
        val mf = loadManifest(context) ?: return emptyList()
        val gameObj = mf.optJSONObject("games")?.optJSONObject(tid) ?: return emptyList()
        val presetRel = gameObj.optString("presets_file", "")
        if (presetRel.isBlank()) return emptyList()
        val pFile = File(repoDir, presetRel)
        if (!pFile.exists()) return emptyList()

        return try {
            val root = JSONObject(pFile.readText(Charsets.UTF_8))
            val arr = root.optJSONArray("presets") ?: return emptyList()
            val out = mutableListOf<PatchPresetOption>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val idsArr = item.optJSONArray("patch_ids") ?: JSONArray()
                val ids = mutableListOf<String>()
                for (j in 0 until idsArr.length()) ids.add(idsArr.optString(j))
                out.add(
                    PatchPresetOption(
                        id = item.optString("id", "preset_$i"),
                        name = item.optString("name", "Preset ${i + 1}"),
                        description = item.optString("description", ""),
                        patchIds = ids
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun applyOfficialPreset(context: Context, titleId: String, preset: PatchPresetOption): List<XmlPatchEntry> {
        val tid = normalizeTitleId(titleId)
        hasCustomXmlFor(context, tid)?.delete()
        saveEnabledIds(context, tid, preset.patchIds.toSet())
        syncToRuntime(context, getBachataRoot(context))
        return loadPatchesForGame(context, tid)
    }

    fun disableAllForGame(context: Context, titleId: String): List<XmlPatchEntry> {
        val tid = normalizeTitleId(titleId)
        val customFile = hasCustomXmlFor(context, tid)
        if (customFile != null) {
            var xml = customFile.readText(Charsets.UTF_8)
            xml = Regex("""isEnabled="true"""").replace(xml, """isEnabled="false"""")
            customFile.writeText(xml, Charsets.UTF_8)
        } else {
            saveEnabledIds(context, tid, emptySet())
        }
        syncToRuntime(context, getBachataRoot(context))
        return loadPatchesForGame(context, tid)
    }

    private fun isResolutionPatchName(name: String): Boolean {
        val n = name.lowercase()
        return "resolution patch" in n || Regex("""\b(480p|540p|720p|900p|1080p|1440p|2160p|960x540|1280x720|1600x900|1920x1080)\b""").containsMatchIn(n)
    }

    fun setPatchEnabled(context: Context, patchName: String, enabled: Boolean): List<XmlPatchEntry> =
        setPatchEnabledForGame(context, getSelectedTitleId(context), patchName, enabled)

    fun setPatchEnabledForGame(
        context: Context,
        titleId: String,
        patchKeyOrName: String,
        enabled: Boolean
    ): List<XmlPatchEntry> {
        val tid = normalizeTitleId(titleId)
        val customFile = hasCustomXmlFor(context, tid)
        if (customFile != null) {
            updateLegacyXmlEnabled(customFile, patchKeyOrName, enabled)
            syncToRuntime(context, getBachataRoot(context))
            return loadPatchesForGame(context, tid)
        }

        val entries = loadPatchesForGame(context, tid)
        val target = entries.firstOrNull { it.id == patchKeyOrName || it.name == patchKeyOrName }
        if (target != null && target.isOfficial) {
            val set = getEnabledIds(context, tid)
            if (enabled) {
                // Prevent conflicting resolution patches from being active simultaneously
                if (isResolutionPatchName(target.name)) {
                    entries.filter { it.id != target.id && isResolutionPatchName(it.name) }
                        .forEach { set.remove(it.id) }
                }
                set.add(target.id)
            } else {
                set.remove(target.id)
            }
            saveEnabledIds(context, tid, set)
            syncToRuntime(context, getBachataRoot(context))
            return loadPatchesForGame(context, tid)
        }

        val fallback = getLegacyFallbackFile(context)
        updateLegacyXmlEnabled(fallback, patchKeyOrName, enabled)
        syncToRuntime(context, getBachataRoot(context))
        return loadPatchesForGame(context, tid)
    }

    // 1-Tap Max FPS: Disables heavy GPU post-processing (Motion Blur, Bloom, DoF, Fog, Reflections, SSAO, Dynamic Shadows)
    fun applyRecommendedPreset(context: Context): List<XmlPatchEntry> =
        applyMaxFpsHeavyEffectsOff(context, getSelectedTitleId(context))

    fun applyMaxFpsHeavyEffectsOff(context: Context, titleId: String, include540p: Boolean = false): List<XmlPatchEntry> {
        val tid = normalizeTitleId(titleId)
        val entries = loadPatchesForGame(context, tid)
        val customFile = hasCustomXmlFor(context, tid)

        if (customFile == null && entries.any { it.isOfficial }) {
            val wanted = linkedSetOf<String>()
            for (e in entries) {
                val nl = e.name.lowercase()
                if (heavyEffectKeywords.any { kw -> kw in nl }) {
                    wanted.add(e.id)
                }
            }
            if (include540p) {
                val res540 = entries.firstOrNull { "540" in it.name.lowercase() && "unverified" !in it.name.lowercase() }
                    ?: entries.firstOrNull { "720" in it.name.lowercase() && "unverified" !in it.name.lowercase() }
                if (res540 != null) wanted.add(res540.id)
            } else {
                val res720 = entries.firstOrNull { "720" in it.name.lowercase() && "unverified" !in it.name.lowercase() }
                if (res720 != null) wanted.add(res720.id)
            }
            saveEnabledIds(context, tid, wanted)
            syncToRuntime(context, getBachataRoot(context))
            return loadPatchesForGame(context, tid)
        }

        val file = customFile ?: getLegacyFallbackFile(context)
        if (!file.exists()) return emptyList()
        var xml = file.readText(Charsets.UTF_8)
        var pickedRes = false
        val tagRegex = Regex("""<Metadata\b([^>]*)>""")
        xml = tagRegex.replace(xml) { m ->
            val attrs = m.groupValues[1]
            val name = Regex("""Name="([^"]*)"""").find(attrs)?.groupValues?.get(1) ?: return@replace m.value
            val nl = name.lowercase()
            var want = heavyEffectKeywords.any { kw -> kw in nl } || "startup black screen" in nl
            if (!pickedRes && ("720p" in nl || (include540p && "540p" in nl))) {
                want = true
                pickedRes = true
            }
            val updatedAttrs = Regex("""isEnabled="(true|false)"""").replace(attrs, """isEnabled="$want"""")
            "<Metadata$updatedAttrs>"
        }
        file.writeText(xml, Charsets.UTF_8)
        syncToRuntime(context, getBachataRoot(context))
        return loadPatchesForGame(context, tid)
    }

    private fun loadLegacyXmlEntries(file: File): List<XmlPatchEntry> {
        if (!file.exists()) return emptyList()
        val xml = file.readText(Charsets.UTF_8)
        val regex = Regex("""<Metadata\b([^>]*)>""")
        val list = mutableListOf<XmlPatchEntry>()
        regex.findAll(xml).forEachIndexed { idx, match ->
            val attrs = match.groupValues[1]
            val name = Regex("""Name="([^"]*)"""").find(attrs)?.groupValues?.get(1) ?: return@forEachIndexed
            val ver = Regex("""AppVer="([^"]*)"""").find(attrs)?.groupValues?.get(1) ?: ""
            val author = Regex("""Author="([^"]*)"""").find(attrs)?.groupValues?.get(1) ?: ""
            val enabled = Regex("""isEnabled="(true|false)"""").find(attrs)?.groupValues?.get(1) == "true"
            list.add(XmlPatchEntry(idx, name, ver, enabled, id = name, author = author, category = "custom", isOfficial = false))
        }
        return list
    }

    private fun updateLegacyXmlEnabled(file: File, patchName: String, enabled: Boolean) {
        if (!file.exists()) return
        var xml = file.readText(Charsets.UTF_8)
        val escaped = Regex.escape(patchName)
        val tagRegex = Regex("""(<Metadata\b[^>]*Name="$escaped"[^>]*isEnabled=")(true|false)("[^>]*>)""")
        xml = tagRegex.replace(xml) { m -> "${m.groupValues[1]}$enabled${m.groupValues[3]}" }
        file.writeText(xml, Charsets.UTF_8)
    }

    // Build exact Bachata 0.2.7 --patch-session JSON file inside bachataStorageRoot
    fun preparePatchSessionForBoot(
        context: Context,
        bachataStorageRoot: File,
        titleId: String,
        gameDir: File
    ): BootPatchSessionResult {
        val tid = normalizeTitleId(titleId)
        val logs = mutableListOf<String>()
        val detectedVer = detectGameAppVer(gameDir, tid)

        // Ensure official repo is seeded and custom legacy XML files + files.json are synced
        val repoDir = ensureOfficialRepoSeeded(context, bachataStorageRoot)
        syncLegacyCustomFiles(context, bachataStorageRoot)

        // If user uploaded a custom XML specifically for this title, let legacy MemoryPatcher XML loader handle it
        val customXml = hasCustomXmlFor(context, tid)
        if (customXml != null) {
            val enabledCnt = loadLegacyXmlEntries(customXml).count { it.isEnabled }
            logs.add("[PGPS4-PATCH] Custom XML active for $tid (AppVer=$detectedVer, enabled=$enabledCnt)")
            return BootPatchSessionResult(null, enabledCnt, detectedVer, logs)
        }

        val mf = loadManifest(context, bachataStorageRoot)
        val gameObj = mf?.optJSONObject("games")?.optJSONObject(tid)
        if (mf == null || gameObj == null || repoDir == null) {
            logs.add("[PGPS4-PATCH] No official patch entry for $tid (AppVer=$detectedVer) — upload custom .XML in Patches tab if available")
            return BootPatchSessionResult(null, 0, detectedVer, logs)
        }

        val enabledIds = getEnabledIds(context, tid)
        if (enabledIds.isEmpty()) {
            logs.add("[PGPS4-PATCH] $tid (AppVer=$detectedVer): 0 XML patches enabled")
            return BootPatchSessionResult(null, 0, detectedVer, logs)
        }

        val repoId = mf.optString("repository_id", "bachata-official")
        val repoRev = mf.optString("revision", "")
        val patchFile = gameObj.optString("patch_file", "")
        val patchSha = gameObj.optString("sha256", "").lowercase()
        val patchesArr = gameObj.optJSONArray("patches") ?: JSONArray()

        // Match enabled IDs against manifest entries and collect exact xml_selector identities
        val validEnabled = JSONArray()
        val identities = JSONArray()
        val appliedNames = mutableListOf<String>()
        val supportedVersions = mutableSetOf<String>()

        for (i in 0 until patchesArr.length()) {
            val p = patchesArr.optJSONObject(i) ?: continue
            val pid = p.optString("id", "")
            val versArr = p.optJSONArray("app_versions")
            if (versArr != null) {
                for (v in 0 until versArr.length()) supportedVersions.add(versArr.optString(v))
            }
            if (pid !in enabledIds) continue

            val sel = p.optJSONObject("xml_selector") ?: continue
            validEnabled.put(pid)
            appliedNames.add(p.optString("name", pid))

            val selOut = JSONObject().apply {
                put("title", sel.optString("title", ""))
                put("name", sel.optString("name", ""))
                put("author", sel.optString("author", ""))
                put("app_ver", sel.optString("app_ver", ""))
                put("app_elf", sel.optString("app_elf", "eboot.bin"))
            }
            identities.put(JSONObject().apply {
                put("id", pid)
                put("xml_selector", selOut)
            })
        }

        if (validEnabled.length() == 0) {
            logs.add("[PGPS4-PATCH] $tid: enabled IDs did not match manifest")
            return BootPatchSessionResult(null, 0, detectedVer, logs)
        }

        val sessionAppVer = detectedVer.ifBlank { supportedVersions.firstOrNull() ?: "01.00" }
        if (supportedVersions.isNotEmpty() && detectedVer.isNotBlank() && detectedVer !in supportedVersions) {
            logs.add("[PGPS4-PATCH] WARNING: $tid detected AppVer=$detectedVer, patches target ${supportedVersions.joinToString("/")} (update may be required)")
        }

        val sessionJson = JSONObject().apply {
            put("schema", 1)
            put("repository_id", repoId)
            put("repository_revision", repoRev)
            put("serial", tid)
            put("app_version", sessionAppVer)
            put("patch_file", patchFile)
            put("patch_sha256", patchSha)
            put("enabled_patch_ids", validEnabled)
            put("identities", identities)
        }

        val sessionDir = File(bachataStorageRoot, "patches/session/$tid").apply { mkdirs() }
        val sessionFile = File(sessionDir, "session.json")
        val tmpFile = File(sessionDir, "session.json.tmp")
        tmpFile.writeText(sessionJson.toString(2), Charsets.UTF_8)
        if (!tmpFile.renameTo(sessionFile)) {
            sessionFile.writeText(sessionJson.toString(2), Charsets.UTF_8)
            tmpFile.delete()
        }

        logs.add("[PGPS4-PATCH] Managed Session READY: $tid AppVer=$sessionAppVer | ${validEnabled.length()} patches: ${appliedNames.joinToString(", ")}")
        return BootPatchSessionResult(sessionFile.absolutePath, validEnabled.length(), sessionAppVer, logs)
    }

    private fun detectGameAppVer(gameDir: File, titleId: String): String {
        val candidates = listOfNotNull(
            gameDir.parentFile?.let { File(it, "$titleId-patch/sce_sys/param.sfo") },
            File("/storage/emulated/0/Documents/$titleId-patch/sce_sys/param.sfo"),
            File(gameDir, "sce_sys/param.sfo"),
            File(gameDir, "param.sfo")
        )
        for (sfo in candidates) {
            val ver = readSfoAppVer(sfo)
            if (!ver.isNullOrBlank()) return ver
        }
        return ""
    }

    private fun readSfoAppVer(file: File): String? {
        if (!file.exists() || !file.isFile || file.length() < 20 || file.length() > 1024 * 1024) return null
        return try {
            val bytes = file.readBytes()
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (bytes[0] != 0x00.toByte() || bytes[1] != 'P'.code.toByte() || bytes[2] != 'S'.code.toByte() || bytes[3] != 'F'.code.toByte()) {
                return null
            }
            val keyTableOff = bb.getInt(8)
            val dataTableOff = bb.getInt(12)
            val entryCount = bb.getInt(16)
            var appVer: String? = null
            var version: String? = null
            for (i in 0 until entryCount) {
                val base = 20 + i * 16
                if (base + 16 > bytes.size) break
                val kOff = bb.getShort(base).toInt() and 0xFFFF
                val fmt = bb.getShort(base + 2).toInt() and 0xFFFF
                val dLen = bb.getInt(base + 4)
                val dOff = bb.getInt(base + 12)
                val kStart = keyTableOff + kOff
                if (kStart >= bytes.size) continue
                var kEnd = kStart
                while (kEnd < bytes.size && bytes[kEnd] != 0.toByte()) kEnd++
                val key = String(bytes, kStart, kEnd - kStart, Charsets.UTF_8)
                if ((key == "APP_VER" || key == "VERSION") && (fmt == 0x0204 || fmt == 0x0004)) {
                    val dStart = dataTableOff + dOff
                    if (dStart < bytes.size && dLen > 0) {
                        val safeLen = dLen.coerceAtMost(bytes.size - dStart)
                        val v = String(bytes, dStart, safeLen, Charsets.UTF_8).trimEnd('\u0000').trim()
                        if (key == "APP_VER" && v.isNotBlank()) appVer = v
                        if (key == "VERSION" && v.isNotBlank()) version = v
                    }
                }
            }
            appVer ?: version
        } catch (_: Throwable) {
            null
        }
    }

    fun syncToRuntime(context: Context, runtimeRoot: File) {
        ensureOfficialRepoSeeded(context, runtimeRoot)
        syncLegacyCustomFiles(context, runtimeRoot)
    }

    private fun syncLegacyCustomFiles(context: Context, runtimeRoot: File) {
        val customFiles = getCustomDir(context).listFiles { f -> f.isFile && f.name.endsWith(".xml", true) }?.toList().orEmpty()
        val legacyDirs = listOf(
            File(runtimeRoot, "patches/shadPS4"),
            File(runtimeRoot, "user/patches/shadPS4"),
            File(runtimeRoot, "patches/GoldHEN"),
            File(runtimeRoot, "user/patches/GoldHEN")
        )
        val indexObj = JSONObject()
        for (f in customFiles) {
            val xml = runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
            val ids = Regex("""<ID>\s*(CUSA\d{5})\s*</ID>""", RegexOption.IGNORE_CASE)
                .findAll(xml).map { it.groupValues[1].uppercase() }.distinct().toList()
                .ifEmpty { listOf(normalizeTitleId(f.nameWithoutExtension)) }
            val arr = JSONArray()
            ids.forEach { arr.put(it) }
            indexObj.put(f.name, arr)
        }

        for (dir in legacyDirs) {
            try {
                dir.mkdirs()
                for (f in customFiles) {
                    f.copyTo(File(dir, f.name), overwrite = true)
                }
                File(dir, "files.json").writeText(indexObj.toString(2), Charsets.UTF_8)
            } catch (_: Exception) {}
        }
    }

    fun importCustomXml(context: Context, inputBytes: ByteArray, rawName: String): Result<List<XmlPatchEntry>> = runCatching {
        if (inputBytes.size < 32) throw IllegalStateException("XML file is empty or too small")
        val text = inputBytes.toString(Charsets.UTF_8)
        if (!text.contains("<Metadata") && !text.contains("<Patch")) {
            throw IllegalStateException("Not a valid PS4 XML patch file")
        }
        val titleIdFromXml = Regex("""<ID>\s*(CUSA\d{5})\s*</ID>""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.uppercase()
        val titleIdFromName = Regex("""(CUSA\d{5})""", RegexOption.IGNORE_CASE)
            .find(rawName)?.groupValues?.get(1)?.uppercase()
        val tid = titleIdFromXml ?: titleIdFromName ?: getSelectedTitleId(context)

        val dst = File(getCustomDir(context), "$tid.xml")
        dst.writeBytes(inputBytes)
        setSelectedTitleId(context, tid)
        syncToRuntime(context, getBachataRoot(context))
        loadPatchesForGame(context, tid)
    }

    fun installGameUpdateZip(context: Context, zipBytes: ByteArray, rawName: String): Result<String> = runCatching {
        if (zipBytes.size < 64) throw IllegalStateException("Invalid ZIP archive")
        val titleMatch = Regex("""(CUSA\d{5})""", RegexOption.IGNORE_CASE).find(rawName)
        val titleId = titleMatch?.groupValues?.get(1)?.uppercase() ?: getSelectedTitleId(context)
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
        ZipInputStream(BufferedInputStream(ByteArrayInputStream(zipBytes))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                var cleanName = entry.name.removePrefix("./").removePrefix("/")
                for (prefix in listOf("$patchDirName/", "${patchDirName.lowercase()}/", "$titleId/")) {
                    if (cleanName.startsWith(prefix, ignoreCase = true)) {
                        cleanName = cleanName.substring(prefix.length)
                        break
                    }
                }
                if (!entry.isDirectory && cleanName.isNotBlank() && !cleanName.contains("..")) {
                    val outFile = File(targetDir, cleanName)
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos, 65536) }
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

    fun getInstalledUpdateStatus(titleId: String = DEFAULT_TITLE_ID): String {
        val tid = normalizeTitleId(titleId)
        val patchDir = File("/storage/emulated/0/Documents/$tid-patch")
        if (!patchDir.exists() || !patchDir.isDirectory) return "$tid-patch: Not Installed"
        val hasEboot = File(patchDir, "eboot.bin").exists()
        val count = patchDir.walkTopDown().count { it.isFile }
        return "$tid-patch: Installed ($count files${if (hasEboot) ", eboot.bin ready" else ""})"
    }
}
