package com.ggtech.pgps4

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class Ps4Game(
    val titleId: String,
    val title: String,
    val gameDir: File,
    val ebootFile: File,
    val appVer: String = ""
)

data class Ps4Patch(
    val titleId: String,
    val title: String,
    val appVer: String,
    val patchDir: File,
    val hasEboot: Boolean,
    val hasSceSys: Boolean
)

object SfoParser {
    private fun isPatchOrModFolderName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.contains("-patch") || lower.contains("-update") || lower.contains("-mods")
    }

    private fun readSfoInDir(dir: File): Map<String, String> {
        val sfo = File(dir, "sce_sys/param.sfo").takeIf { it.exists() }
            ?: File(dir, "param.sfo").takeIf { it.exists() }
        return if (sfo != null) parseSfo(sfo) else emptyMap()
    }

    fun scanGames(rootDir: File): List<Ps4Game> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
        val games = mutableListOf<Ps4Game>()
        val candidates = mutableListOf<File>()

        if (File(rootDir, "eboot.bin").exists()) {
            candidates.add(rootDir)
        }
        rootDir.listFiles()
            ?.filter { it.isDirectory && !isPatchOrModFolderName(it.name) }
            ?.sortedBy { it.name.lowercase() }
            ?.forEach { sub ->
                if (File(sub, "eboot.bin").exists()) {
                    candidates.add(sub)
                }
            }

        for (dir in candidates) {
            val eboot = File(dir, "eboot.bin")
            val parsed = readSfoInDir(dir)
            val titleId = parsed["TITLE_ID"]?.ifBlank { null } ?: dir.name
            val title = parsed["TITLE"]?.ifBlank { null } ?: dir.name
            val appVer = parsed["APP_VER"] ?: parsed["VERSION"] ?: ""
            games.add(Ps4Game(titleId, title, dir, eboot, appVer))
        }
        return games
    }

    fun inspectPatchDir(dir: File): Ps4Patch? {
        if (!dir.exists() || !dir.isDirectory) return null
        val hasEboot = File(dir, "eboot.bin").exists()
        val hasSceSys = File(dir, "sce_sys").isDirectory
        if (!hasEboot && !hasSceSys) return null

        val parsed = readSfoInDir(dir)
        val folderPrefixId = Regex("([A-Z]{4}\\d{5})", RegexOption.IGNORE_CASE)
            .find(dir.name)?.groupValues?.getOrNull(1)?.uppercase()
        val titleId = parsed["TITLE_ID"]?.ifBlank { null } ?: folderPrefixId ?: dir.name
        val title = parsed["TITLE"]?.ifBlank { null } ?: dir.name
        val appVer = parsed["APP_VER"] ?: parsed["VERSION"] ?: ""
        return Ps4Patch(titleId, title, appVer, dir, hasEboot, hasSceSys)
    }

    fun scanPatches(rootDir: File): List<Ps4Patch> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
        val patches = mutableListOf<Ps4Patch>()

        inspectPatchDir(rootDir)?.let { patches.add(it) }

        rootDir.listFiles()
            ?.filter { it.isDirectory && isPatchOrModFolderName(it.name) }
            ?.sortedBy { it.name.lowercase() }
            ?.forEach { sub ->
                inspectPatchDir(sub)?.let { patches.add(it) }
            }
        return patches.distinctBy { it.patchDir.absolutePath }
    }

    fun findMatchingPatch(game: Ps4Game, customPatchPath: String?): Ps4Patch? {
        val tid = game.titleId.uppercase()

        if (!customPatchPath.isNullOrBlank()) {
            val customDir = File(customPatchPath.trim())
            if (customDir.exists() && customDir.isDirectory) {
                val direct = inspectPatchDir(customDir)
                if (direct != null) {
                    val sameAsBase = direct.patchDir.canonicalPath == game.gameDir.canonicalPath
                    if (!sameAsBase && (direct.titleId.equals(tid, ignoreCase = true) ||
                                customDir.name.contains(tid, ignoreCase = true) ||
                                isPatchOrModFolderName(customDir.name))) {
                        return direct
                    }
                }
                val subMatch = customDir.listFiles()
                    ?.filter { it.isDirectory && it.canonicalPath != game.gameDir.canonicalPath }
                    ?.sortedBy { it.name.lowercase() }
                    ?.mapNotNull { sub ->
                        val p = inspectPatchDir(sub) ?: return@mapNotNull null
                        val nameMatches = sub.name.startsWith("$tid-patch", ignoreCase = true) ||
                            sub.name.startsWith("$tid-update", ignoreCase = true) ||
                            (isPatchOrModFolderName(sub.name) && p.titleId.equals(tid, ignoreCase = true))
                        if (nameMatches) p else null
                    }
                    ?.firstOrNull()
                if (subMatch != null) return subMatch
            }
        }

        val parent = game.gameDir.parentFile ?: return null
        val exactCandidates = listOf(
            File(parent, "${game.gameDir.name}-UPDATE"),
            File(parent, "${game.gameDir.name}-patch"),
            File(parent, "$tid-UPDATE"),
            File(parent, "$tid-patch")
        )
        for (c in exactCandidates) {
            inspectPatchDir(c)?.let { return it }
        }
        return parent.listFiles()
            ?.filter {
                it.isDirectory &&
                    it.canonicalPath != game.gameDir.canonicalPath &&
                    (it.name.startsWith("$tid-patch", ignoreCase = true) ||
                        it.name.startsWith("$tid-update", ignoreCase = true))
            }
            ?.sortedBy { it.name.lowercase() }
            ?.mapNotNull { inspectPatchDir(it) }
            ?.firstOrNull()
    }

    private fun parseSfo(sfoFile: File): Map<String, String> {
        val result = mutableMapOf<String, String>()
        try {
            RandomAccessFile(sfoFile, "r").use { raf ->
                val header = ByteArray(20)
                if (raf.read(header) != 20) return result
                val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val magic = buf.int
                if (magic != 0x46535000) return result
                buf.int
                val keyTableOffset = buf.int
                val dataTableOffset = buf.int
                val entriesCount = buf.int

                for (i in 0 until entriesCount) {
                    raf.seek(20L + i * 16L)
                    val entryBytes = ByteArray(16)
                    raf.readFully(entryBytes)
                    val eBuf = ByteBuffer.wrap(entryBytes).order(ByteOrder.LITTLE_ENDIAN)
                    val keyOffset = eBuf.short.toInt() and 0xFFFF
                    val dataFmt = eBuf.short.toInt() and 0xFFFF
                    val dataLen = eBuf.int
                    eBuf.int
                    val dataOffset = eBuf.int

                    if (dataFmt == 0x0204 && dataLen > 0) {
                        val key = readNullTerminated(raf, keyTableOffset.toLong() + keyOffset)
                        val valBytes = ByteArray(dataLen)
                        raf.seek(dataTableOffset.toLong() + dataOffset)
                        raf.readFully(valBytes)
                        val value = String(valBytes, Charsets.UTF_8).trimEnd('\u0000')
                        result[key] = value
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun readNullTerminated(raf: RandomAccessFile, offset: Long): String {
        raf.seek(offset)
        val out = ArrayList<Byte>()
        while (true) {
            val b = raf.read()
            if (b <= 0) break
            out.add(b.toByte())
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}
