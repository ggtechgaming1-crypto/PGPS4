package com.ggtech.pgps4

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale

data class Ps4BinaryInfo(
    val name: String,
    val filePath: String?,
    val sizeBytes: Long,
    val format: String,
    val magicHex: String,
    val elfType: String,
    val elfMachine: String,
    val entryPointHex: String,
    val programHeaders: Int,
    val selfSegments: Int,
    val sfoTitle: String?,
    val sfoTitleId: String?,
    val detectedModules: List<String>
) {
    fun formattedSize(): String {
        if (sizeBytes <= 0L) return "0.00 MB"
        val mb = sizeBytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%.2f MB", mb)
        }
    }
}

object Ps4ElfInspector {

    private val MODULE_REGEX = Regex("[A-Za-z0-9_.-]{3,48}\\.(?:sprx|prx)")

    private fun describeElfType(eType: Int): String {
        return when (eType) {
            0x0001 -> "ET_REL"
            0x0002 -> "ET_EXEC"
            0x0003 -> "ET_DYN"
            0xFE00 -> "ET_SCE_EXEC"
            0xFE10 -> "ET_SCE_REPLAY_EXEC"
            0xFE18 -> "ET_SCE_DYNEXEC"
            0xFE19 -> "ET_SCE_DYNAMIC"
            else -> String.format(Locale.US, "0x%04X", eType)
        }
    }

    private fun describeMachine(eMachine: Int): String {
        return when (eMachine) {
            0x003E -> "x86_64"
            0x00B7 -> "AArch64"
            0x0028 -> "ARM32"
            0x0003 -> "x86"
            else -> String.format(Locale.US, "0x%04X", eMachine)
        }
    }

    private fun isElfAt(buf: ByteArray, offset: Int, limit: Int): Boolean {
        if (offset < 0 || offset + 4 > limit) return false
        return buf[offset] == 0x7F.toByte() &&
            buf[offset + 1] == 'E'.code.toByte() &&
            buf[offset + 2] == 'L'.code.toByte() &&
            buf[offset + 3] == 'F'.code.toByte()
    }

    private fun findEmbeddedElfOffset(buf: ByteArray, limit: Int, segCount: Int): Int {
        val expected = 0x20 + segCount * 0x20
        if (isElfAt(buf, expected, limit)) return expected
        val scanEnd = (limit - 64).coerceAtMost(8192)
        for (i in 0x20..scanEnd step 4) {
            if (isElfAt(buf, i, limit)) return i
        }
        return -1
    }

    private fun extractModuleNames(buf: ByteArray, readBytes: Int): List<String> {
        if (readBytes <= 0) return emptyList()
        val text = String(buf, 0, readBytes, StandardCharsets.ISO_8859_1)
        return MODULE_REGEX.findAll(text)
            .map { it.value }
            .distinct()
            .take(24)
            .toList()
    }

    private fun parseBytes(
        name: String,
        filePath: String?,
        sizeBytes: Long,
        sample: ByteArray,
        readBytes: Int,
        sfoTitle: String?,
        sfoTitleId: String?
    ): Ps4BinaryInfo {
        if (readBytes < 4) {
            return Ps4BinaryInfo(
                name = name,
                filePath = filePath,
                sizeBytes = sizeBytes,
                format = "Empty/Short",
                magicHex = "0x00000000",
                elfType = "-",
                elfMachine = "-",
                entryPointHex = "-",
                programHeaders = 0,
                selfSegments = 0,
                sfoTitle = sfoTitle,
                sfoTitleId = sfoTitleId,
                detectedModules = emptyList()
            )
        }

        val magicBe = ByteBuffer.wrap(sample, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        val magicHex = String.format(Locale.US, "0x%08X", magicBe)

        val isSelf = sample[0] == 0x4F.toByte() &&
            sample[1] == 0x15.toByte() &&
            sample[2] == 0x3D.toByte() &&
            sample[3] == 0x1D.toByte()
        val isRawElf = isElfAt(sample, 0, readBytes)

        var selfSegments = 0
        val elfOffset: Int
        val formatLabel: String

        if (isSelf) {
            formatLabel = "PS4 SELF/FSELF"
            if (readBytes >= 0x1A) {
                selfSegments = ByteBuffer.wrap(sample, 0x18, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            }
            elfOffset = findEmbeddedElfOffset(sample, readBytes, selfSegments)
        } else if (isRawElf) {
            val elfClass = if (readBytes >= 5) sample[4].toInt() else 0
            formatLabel = when (elfClass) {
                2 -> "ELF64"
                1 -> "ELF32"
                else -> "ELF"
            }
            elfOffset = 0
        } else {
            formatLabel = "Unknown"
            elfOffset = -1
        }

        var elfType = "-"
        var elfMachine = "-"
        var entryHex = "-"
        var phNum = 0

        if (elfOffset >= 0 && elfOffset + 64 <= readBytes) {
            val bb = ByteBuffer.wrap(sample, elfOffset, 64).order(ByteOrder.LITTLE_ENDIAN)
            val is64 = sample[elfOffset + 4].toInt() == 2
            val eTypeVal = bb.getShort(16).toInt() and 0xFFFF
            val eMachVal = bb.getShort(18).toInt() and 0xFFFF
            elfType = describeElfType(eTypeVal)
            elfMachine = describeMachine(eMachVal)
            if (is64) {
                val entry = bb.getLong(24)
                entryHex = String.format(Locale.US, "0x%X", entry)
                phNum = bb.getShort(56).toInt() and 0xFFFF
            } else {
                val entry = bb.getInt(24).toLong() and 0xFFFFFFFFL
                entryHex = String.format(Locale.US, "0x%X", entry)
                phNum = bb.getShort(44).toInt() and 0xFFFF
            }
        }

        val modules = extractModuleNames(sample, readBytes)

        return Ps4BinaryInfo(
            name = name,
            filePath = filePath,
            sizeBytes = sizeBytes,
            format = formatLabel,
            magicHex = magicHex,
            elfType = elfType,
            elfMachine = elfMachine,
            entryPointHex = entryHex,
            programHeaders = phNum,
            selfSegments = selfSegments,
            sfoTitle = sfoTitle,
            sfoTitleId = sfoTitleId,
            detectedModules = modules
        )
    }

    fun inspectFile(file: File, sfoTitle: String? = null, sfoTitleId: String? = null): Ps4BinaryInfo {
        val size = if (file.exists() && file.isFile) file.length().coerceAtLeast(0L) else 0L
        val sampleSize = size.coerceAtMost(262144L).toInt().coerceAtLeast(0)
        val sample = ByteArray(sampleSize)
        var read = 0
        if (sampleSize > 0) {
            try {
                file.inputStream().use { input ->
                    var offset = 0
                    while (offset < sampleSize) {
                        val n = input.read(sample, offset, sampleSize - offset)
                        if (n <= 0) break
                        offset += n
                    }
                    read = offset
                }
            } catch (_: Exception) {
            }
        }
        return parseBytes(file.name, file.absolutePath, size, sample, read, sfoTitle, sfoTitleId)
    }

    fun inspectUri(resolver: ContentResolver, uri: Uri): Ps4BinaryInfo {
        var displayName = "binary"
        var size = 0L
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) displayName = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                }
            }
        } catch (_: Exception) {
        }

        val sample = ByteArray(262144)
        var read = 0
        try {
            resolver.openInputStream(uri)?.use { input ->
                var offset = 0
                while (offset < sample.size) {
                    val n = input.read(sample, offset, sample.size - offset)
                    if (n <= 0) break
                    offset += n
                }
                read = offset
                if (size == 0L && read > 0) size = read.toLong()
            }
        } catch (_: Exception) {
        }

        return parseBytes(displayName, null, size, sample, read, null, null)
    }

    fun scanUnpackedGames(gamesRoot: File): List<Ps4BinaryInfo> {
        if (!gamesRoot.exists() || !gamesRoot.isDirectory) return emptyList()
        val found = mutableListOf<Ps4BinaryInfo>()
        val folders = gamesRoot.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        for (dir in folders) {
            val eboot = File(dir, "eboot.bin")
            if (!eboot.exists() || !eboot.isFile) continue
            val sfoFile = File(dir, "sce_sys/param.sfo")
            val sfo = if (sfoFile.exists() && sfoFile.isFile && sfoFile.length() in 20L..(1024L * 1024L)) {
                try {
                    ParamSfoParser.parse(sfoFile.readBytes())
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            val info = inspectFile(eboot, sfo?.title, sfo?.titleId)
            found.add(info.copy(name = "${dir.name}/eboot.bin"))
        }
        return found.sortedBy { it.name.lowercase() }
    }
}
