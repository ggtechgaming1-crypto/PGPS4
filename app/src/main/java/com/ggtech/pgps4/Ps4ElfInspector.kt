package com.ggtech.pgps4

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.CRC32

data class ElfSegmentInfo(
    val typeName: String,
    val flagsStr: String,
    val vaddr: Long,
    val memSize: Long,
    val fileSize: Long,
    val align: Long
) {
    fun summary(): String {
        return "$typeName [$flagsStr] va:0x${java.lang.Long.toHexString(vaddr)} mem:${memSize}B file:${fileSize}B"
    }
}

data class Ps4BinaryInfo(
    val name: String,
    val filePath: String?,
    val iconPath: String?,
    val sizeBytes: Long,
    val headerCrc32Hex: String,
    val format: String,
    val magicHex: String,
    val elfType: String,
    val elfMachine: String,
    val entryPointHex: String,
    val programHeaders: Int,
    val selfSegments: Int,
    val dynamicTagsCount: Int,
    val sceNeededModulesCount: Int,
    val loadVaddrMin: Long,
    val loadVaddrMax: Long,
    val totalLoadMemBytes: Long,
    val segments: List<ElfSegmentInfo>,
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

    fun formattedLoadFootprint(): String {
        if (totalLoadMemBytes <= 0L) return "0 MB"
        val mb = totalLoadMemBytes / (1024.0 * 1024.0)
        return String.format(
            Locale.US,
            "%.2f MB (0x%X..0x%X)",
            mb,
            loadVaddrMin,
            loadVaddrMax
        )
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

    private fun describePhType(pType: Int): String {
        return when (pType) {
            0x00000000 -> "PT_NULL"
            0x00000001 -> "PT_LOAD"
            0x00000002 -> "PT_DYNAMIC"
            0x00000003 -> "PT_INTERP"
            0x00000004 -> "PT_NOTE"
            0x00000006 -> "PT_PHDR"
            0x00000007 -> "PT_TLS"
            0x60000000 -> "PT_SCE_RELA"
            0x61000000 -> "PT_SCE_DYNLIBDATA"
            0x61000001 -> "PT_SCE_PROCPARAM"
            0x61000002 -> "PT_SCE_MODULE_PARAM"
            0x61000010 -> "PT_SCE_RELRO"
            0x6474E550 -> "PT_GNU_EH_FRAME"
            0x6474E551 -> "PT_GNU_STACK"
            0x6FFFFF00 -> "PT_SCE_COMMENT"
            0x6FFFFF01 -> "PT_SCE_VERSION"
            else -> String.format(Locale.US, "0x%08X", pType)
        }
    }

    private fun formatPhFlags(flags: Int): String {
        val r = if ((flags and 0x4) != 0) 'R' else '-'
        val w = if ((flags and 0x2) != 0) 'W' else '-'
        val x = if ((flags and 0x1) != 0) 'X' else '-'
        return "$r$w$x"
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
            .take(36)
            .toList()
    }

    private fun computeCrc32Hex(buf: ByteArray, len: Int): String {
        if (len <= 0) return "00000000"
        val crc = CRC32()
        crc.update(buf, 0, len)
        return String.format(Locale.US, "%08X", crc.value)
    }

    private fun parseBytes(
        name: String,
        filePath: String?,
        iconPath: String?,
        sizeBytes: Long,
        sample: ByteArray,
        readBytes: Int,
        sfoTitle: String?,
        sfoTitleId: String?
    ): Ps4BinaryInfo {
        val crcHex = computeCrc32Hex(sample, readBytes.coerceAtMost(65536))
        if (readBytes < 4) {
            return Ps4BinaryInfo(
                name = name,
                filePath = filePath,
                iconPath = iconPath,
                sizeBytes = sizeBytes,
                headerCrc32Hex = crcHex,
                format = "Empty/Short",
                magicHex = "0x00000000",
                elfType = "-",
                elfMachine = "-",
                entryPointHex = "-",
                programHeaders = 0,
                selfSegments = 0,
                dynamicTagsCount = 0,
                sceNeededModulesCount = 0,
                loadVaddrMin = 0L,
                loadVaddrMax = 0L,
                totalLoadMemBytes = 0L,
                segments = emptyList(),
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
        var dynTagCount = 0
        var sceNeededCount = 0
        val parsedSegments = mutableListOf<ElfSegmentInfo>()
        var minVa = Long.MAX_VALUE
        var maxVa = 0L
        var totalLoadMem = 0L

        if (elfOffset >= 0 && elfOffset + 64 <= readBytes) {
            val bb = ByteBuffer.wrap(sample, elfOffset, 64).order(ByteOrder.LITTLE_ENDIAN)
            val is64 = sample[elfOffset + 4].toInt() == 2
            val eTypeVal = bb.getShort(16).toInt() and 0xFFFF
            val eMachVal = bb.getShort(18).toInt() and 0xFFFF
            elfType = describeElfType(eTypeVal)
            elfMachine = describeMachine(eMachVal)
            if (is64) {
                val entry = bb.getLong(24)
                val phOff = bb.getLong(32)
                val phEntSize = bb.getShort(54).toInt() and 0xFFFF
                phNum = bb.getShort(56).toInt() and 0xFFFF
                entryHex = String.format(Locale.US, "0x%X", entry)

                var dynFileOff = -1L
                var dynFileSize = 0L

                if (phEntSize >= 56 && phOff > 0L && phOff < readBytes.toLong()) {
                    val basePh = elfOffset + phOff.toInt()
                    val count = phNum.coerceAtMost(48)
                    for (i in 0 until count) {
                        val off = basePh + i * phEntSize
                        if (off < 0 || off + 56 > readBytes) break
                        val phBb = ByteBuffer.wrap(sample, off, 56).order(ByteOrder.LITTLE_ENDIAN)
                        val pType = phBb.getInt(0)
                        val pFlags = phBb.getInt(4)
                        val pOffset = phBb.getLong(8)
                        val pVaddr = phBb.getLong(16)
                        val pFilesz = phBb.getLong(32).coerceAtLeast(0L)
                        val pMemsz = phBb.getLong(40).coerceAtLeast(0L)
                        val pAlign = phBb.getLong(48).coerceAtLeast(0L)
                        parsedSegments.add(
                            ElfSegmentInfo(
                                typeName = describePhType(pType),
                                flagsStr = formatPhFlags(pFlags),
                                vaddr = pVaddr,
                                memSize = pMemsz,
                                fileSize = pFilesz,
                                align = pAlign
                            )
                        )
                        if (pType == 1 && pMemsz > 0L) {
                            if (pVaddr < minVa) minVa = pVaddr
                            val endVa = pVaddr + pMemsz
                            if (endVa > maxVa) maxVa = endVa
                            totalLoadMem += pMemsz
                        } else if (pType == 2 && pOffset > 0L && pFilesz >= 16L) {
                            dynFileOff = pOffset
                            dynFileSize = pFilesz
                        }
                    }
                }

                // Walk Elf64_Dyn table if inside loaded sample (raw ELF64 / decrypted FSELF)
                if (dynFileOff > 0L && dynFileSize >= 16L) {
                    val startAbs = elfOffset + dynFileOff.toInt()
                    val maxEntries = (dynFileSize / 16L).coerceAtMost(256L).toInt()
                    if (startAbs > 0 && startAbs + 16 <= readBytes) {
                        for (i in 0 until maxEntries) {
                            val pos = startAbs + i * 16
                            if (pos + 16 > readBytes) break
                            val dBb = ByteBuffer.wrap(sample, pos, 16).order(ByteOrder.LITTLE_ENDIAN)
                            val dTag = dBb.getLong(0)
                            if (dTag == 0L) break // DT_NULL
                            dynTagCount++
                            if (dTag == 1L || dTag == 0x6100000FL) { // DT_NEEDED or DT_SCE_NEEDED_MODULE
                                sceNeededCount++
                            }
                        }
                    }
                }
            } else {
                val entry = bb.getInt(24).toLong() and 0xFFFFFFFFL
                entryHex = String.format(Locale.US, "0x%X", entry)
                phNum = bb.getShort(44).toInt() and 0xFFFF
            }
        }

        if (minVa == Long.MAX_VALUE) minVa = 0L
        val modules = extractModuleNames(sample, readBytes)

        return Ps4BinaryInfo(
            name = name,
            filePath = filePath,
            iconPath = iconPath,
            sizeBytes = sizeBytes,
            headerCrc32Hex = crcHex,
            format = formatLabel,
            magicHex = magicHex,
            elfType = elfType,
            elfMachine = elfMachine,
            entryPointHex = entryHex,
            programHeaders = phNum,
            selfSegments = selfSegments,
            dynamicTagsCount = dynTagCount,
            sceNeededModulesCount = sceNeededCount,
            loadVaddrMin = minVa,
            loadVaddrMax = maxVa,
            totalLoadMemBytes = totalLoadMem,
            segments = parsedSegments,
            sfoTitle = sfoTitle,
            sfoTitleId = sfoTitleId,
            detectedModules = modules
        )
    }

    fun inspectFile(
        file: File,
        sfoTitle: String? = null,
        sfoTitleId: String? = null,
        iconPath: String? = null
    ): Ps4BinaryInfo {
        val size = if (file.exists() && file.isFile) file.length().coerceAtLeast(0L) else 0L
        val sampleSize = size.coerceAtMost(524288L).toInt().coerceAtLeast(0)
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
        return parseBytes(file.name, file.absolutePath, iconPath, size, sample, read, sfoTitle, sfoTitleId)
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

        val sample = ByteArray(524288)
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

        return parseBytes(displayName, null, null, size, sample, read, null, null)
    }

    fun scanUnpackedGames(gamesRoot: File): List<Ps4BinaryInfo> {
        if (!gamesRoot.exists() || !gamesRoot.isDirectory) return emptyList()
        val found = mutableListOf<Ps4BinaryInfo>()
        val folders = gamesRoot.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        for (dir in folders) {
            val eboot = File(dir, "eboot.bin")
            if (!eboot.exists() || !eboot.isFile) continue
            val sfoFile = File(dir, "sce_sys/param.sfo")
            val iconFile = File(dir, "sce_sys/icon0.png")
            val iconPath = if (iconFile.exists() && iconFile.isFile) iconFile.absolutePath else null
            val sfo = if (sfoFile.exists() && sfoFile.isFile && sfoFile.length() in 20L..(1024L * 1024L)) {
                try {
                    ParamSfoParser.parse(sfoFile.readBytes())
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            val info = inspectFile(eboot, sfo?.title, sfo?.titleId, iconPath)
            found.add(info.copy(name = "${dir.name}/eboot.bin"))
        }
        return found.sortedBy { it.name.lowercase() }
    }
}
