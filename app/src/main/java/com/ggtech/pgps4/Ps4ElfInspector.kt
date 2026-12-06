package com.ggtech.pgps4

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.Inflater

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
        return String.format(Locale.US, "%.2f MB (0x%X..0x%X)", mb, loadVaddrMin, loadVaddrMax)
    }
}

object Ps4ElfInspector {

    private data class SelfSegEntry(
        val flags: Long,
        val fileOffset: Long,
        val compressedSize: Long,
        val uncompressedSize: Long
    ) {
        val isEncrypted: Boolean get() = (flags and 0x2L) != 0L
        val isCompressed: Boolean get() = (flags and 0x8L) != 0L
        val hasBlocks: Boolean get() = (flags and 0x800L) != 0L
        val phdrIndex: Int get() = ((flags ushr 20) and 0xFFFL).toInt()
    }

    private data class RawPhdr(
        val index: Int,
        val pType: Int,
        val pFlags: Int,
        val pOffset: Long,
        val pVaddr: Long,
        val pFilesz: Long,
        val pMemsz: Long,
        val pAlign: Long
    )

    private val MODULE_REGEX = Regex(
        "(?:libSce[A-Za-z0-9_]{2,40}|libkernel(?:_[a-z]+)?|libSceLibcInternal|[A-Za-z0-9_.-]{3,48}\\.(?:sprx|prx))"
    )

    private fun readU16Le(buf: ByteArray, off: Int): Int {
        return (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun readU32Le(buf: ByteArray, off: Int): Int {
        return (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)
    }

    private fun readU32Be(buf: ByteArray, off: Int): Int {
        return ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)
    }

    private fun readU64Le(buf: ByteArray, off: Int): Long {
        val lo = readU32Le(buf, off).toLong() and 0xFFFFFFFFL
        val hi = readU32Le(buf, off + 4).toLong() and 0xFFFFFFFFL
        return lo or (hi shl 32)
    }

    private fun describeElfType(eType: Int): String = when (eType) {
        0x0001 -> "ET_REL"
        0x0002 -> "ET_EXEC"
        0x0003 -> "ET_DYN"
        0xFE00 -> "ET_SCE_EXEC"
        0xFE10 -> "ET_SCE_REPLAY_EXEC"
        0xFE18 -> "ET_SCE_DYNEXEC"
        0xFE19 -> "ET_SCE_DYNAMIC"
        else -> String.format(Locale.US, "0x%04X", eType)
    }

    private fun describeMachine(eMachine: Int): String = when (eMachine) {
        0x003E -> "x86_64"
        0x00B7 -> "AArch64"
        0x0028 -> "ARM32"
        0x0003 -> "x86"
        else -> String.format(Locale.US, "0x%04X", eMachine)
    }

    private fun describePhType(pType: Int): String = when (pType) {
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
        val scanEnd = (limit - 64).coerceAtMost(16384)
        for (i in 0x20..scanEnd step 4) {
            if (isElfAt(buf, i, limit)) return i
        }
        return -1
    }

    private fun parseSelfSegments(buf: ByteArray, limit: Int, segCount: Int): List<SelfSegEntry> {
        val list = mutableListOf<SelfSegEntry>()
        val safeCount = segCount.coerceIn(0, 128)
        for (i in 0 until safeCount) {
            val pos = 0x20 + i * 0x20
            if (pos + 0x20 > limit) break
            list.add(
                SelfSegEntry(
                    flags = readU64Le(buf, pos),
                    fileOffset = readU64Le(buf, pos + 8),
                    compressedSize = readU64Le(buf, pos + 16),
                    uncompressedSize = readU64Le(buf, pos + 24)
                )
            )
        }
        return list
    }

    private fun decompressZlib(input: ByteArray, expectedSize: Int): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(input)
            val maxOut = 4 * 1024 * 1024
            val out = ByteArrayOutputStream(expectedSize.coerceIn(1024, maxOut))
            val chunk = ByteArray(16384)
            var total = 0
            while (!inflater.finished() && total < maxOut) {
                val n = inflater.inflate(chunk)
                if (n <= 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(chunk, 0, n)
                    total += n
                }
            }
            out.toByteArray()
        } catch (_: Exception) {
            input
        } finally {
            inflater.end()
        }
    }

    private fun readSegmentBytesFromFile(
        file: File,
        fileSize: Long,
        isSelf: Boolean,
        selfSegs: List<SelfSegEntry>,
        phdr: RawPhdr
    ): ByteArray? {
        val maxRead = 4 * 1024 * 1024
        return try {
            if (isSelf) {
                val seg = selfSegs.firstOrNull { it.hasBlocks && it.phdrIndex == phdr.index }
                    ?: selfSegs.firstOrNull { it.phdrIndex == phdr.index && it.compressedSize > 0L }
                    ?: return null
                if (seg.isEncrypted || seg.fileOffset <= 0L || seg.compressedSize <= 0L) return null
                if (seg.fileOffset >= fileSize) return null
                val toRead = seg.compressedSize.coerceAtMost(fileSize - seg.fileOffset).coerceAtMost(maxRead.toLong()).toInt()
                if (toRead <= 0) return null
                val raw = ByteArray(toRead)
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(seg.fileOffset)
                    raf.readFully(raw)
                }
                if (seg.isCompressed) decompressZlib(raw, seg.uncompressedSize.toInt()) else raw
            } else {
                if (phdr.pOffset <= 0L || phdr.pFilesz <= 0L || phdr.pOffset >= fileSize) return null
                val toRead = phdr.pFilesz.coerceAtMost(fileSize - phdr.pOffset).coerceAtMost(maxRead.toLong()).toInt()
                if (toRead <= 0) return null
                val raw = ByteArray(toRead)
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(phdr.pOffset)
                    raf.readFully(raw)
                }
                raw
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractModuleNames(buf: ByteArray, readBytes: Int): List<String> {
        if (readBytes <= 0) return emptyList()
        val text = String(buf, 0, readBytes, StandardCharsets.ISO_8859_1)
        return MODULE_REGEX.findAll(text)
            .map { it.value }
            .filter { it.length >= 5 }
            .distinct()
            .take(48)
            .toList()
    }

    private fun countDynamicTags(dynBytes: ByteArray): Pair<Int, Int> {
        var tags = 0
        var needed = 0
        val maxEntries = (dynBytes.size / 16).coerceAtMost(512)
        for (i in 0 until maxEntries) {
            val pos = i * 16
            val dTag = readU64Le(dynBytes, pos)
            if (dTag == 0L) break
            tags++
            if (dTag == 1L || dTag == 0x6100000FL) needed++
        }
        return Pair(tags, needed)
    }

    private fun computeCrc32Hex(buf: ByteArray, len: Int): String {
        if (len <= 0) return "00000000"
        val crc = CRC32()
        crc.update(buf, 0, len)
        return String.format(Locale.US, "%08X", crc.value)
    }

    private fun findChildIgnoreCase(dir: File, targetName: String): File? {
        val exact = File(dir, targetName)
        if (exact.exists()) return exact
        return dir.listFiles()?.firstOrNull { it.name.equals(targetName, ignoreCase = true) }
    }

    fun extractDynlibBytes(file: File): ByteArray? {
        if (!file.exists() || !file.isFile) return null
        val fileSize = file.length()
        if (fileSize < 64L) return null
        val hdrSize = fileSize.coerceAtMost(65536L).toInt()
        val hdr = ByteArray(hdrSize)
        try {
            file.inputStream().use { input ->
                var off = 0
                while (off < hdrSize) {
                    val n = input.read(hdr, off, hdrSize - off)
                    if (n <= 0) break
                    off += n
                }
            }
        } catch (_: Exception) {
            return null
        }

        val isSelf = hdr[0] == 0x4F.toByte() && hdr[1] == 0x15.toByte() &&
            hdr[2] == 0x3D.toByte() && hdr[3] == 0x1D.toByte()
        val selfSegs = if (isSelf && hdrSize >= 0x20) parseSelfSegments(hdr, hdrSize, readU16Le(hdr, 0x18)) else emptyList()
        val elfOff = if (isSelf) findEmbeddedElfOffset(hdr, hdrSize, selfSegs.size) else if (isElfAt(hdr, 0, hdrSize)) 0 else -1
        if (elfOff < 0 || elfOff + 64 > hdrSize || hdr[elfOff + 4].toInt() != 2) return null

        val phOff = readU64Le(hdr, elfOff + 32)
        val phEntSize = readU16Le(hdr, elfOff + 54)
        val phNum = readU16Le(hdr, elfOff + 56).coerceAtMost(64)
        if (phEntSize < 56 || phOff <= 0L) return null

        for (i in 0 until phNum) {
            val pos = elfOff + phOff.toInt() + i * phEntSize
            if (pos < 0 || pos + 56 > hdrSize) break
            val pType = readU32Le(hdr, pos)
            if (pType == 0x61000000) { // PT_SCE_DYNLIBDATA
                val rawPh = RawPhdr(
                    index = i,
                    pType = pType,
                    pFlags = readU32Le(hdr, pos + 4),
                    pOffset = readU64Le(hdr, pos + 8),
                    pVaddr = readU64Le(hdr, pos + 16),
                    pFilesz = readU64Le(hdr, pos + 32),
                    pMemsz = readU64Le(hdr, pos + 40),
                    pAlign = readU64Le(hdr, pos + 48)
                )
                return readSegmentBytesFromFile(file, fileSize, isSelf, selfSegs, rawPh)
            }
        }
        return null
    }

    private fun parseBytes(
        name: String,
        file: File?,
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
                name, file?.absolutePath, iconPath, sizeBytes, crcHex, "Empty/Short", "0x00000000",
                "-", "-", "-", 0, 0, 0, 0, 0L, 0L, 0L, emptyList(), sfoTitle, sfoTitleId, emptyList()
            )
        }

        val magicHex = String.format(Locale.US, "0x%08X", readU32Be(sample, 0))
        val isSelf = sample[0] == 0x4F.toByte() && sample[1] == 0x15.toByte() &&
            sample[2] == 0x3D.toByte() && sample[3] == 0x1D.toByte()
        val isRawElf = isElfAt(sample, 0, readBytes)

        var selfSegs = emptyList<SelfSegEntry>()
        var selfSegments = 0
        val elfOffset: Int
        val formatLabel: String

        if (isSelf) {
            if (readBytes >= 0x1A) {
                selfSegments = readU16Le(sample, 0x18)
                selfSegs = parseSelfSegments(sample, readBytes, selfSegments)
            }
            val dataSegs = selfSegs.filter { it.hasBlocks }
            val anyEnc = dataSegs.any { it.isEncrypted }
            val anyComp = dataSegs.any { it.isCompressed }
            formatLabel = when {
                anyEnc -> "PS4 SELF (Encrypted)"
                anyComp -> "PS4 FSELF (zlib)"
                else -> "PS4 FSELF"
            }
            elfOffset = findEmbeddedElfOffset(sample, readBytes, selfSegments)
        } else if (isRawElf) {
            formatLabel = when (if (readBytes >= 5) sample[4].toInt() else 0) {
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
        val rawPhdrs = mutableListOf<RawPhdr>()
        var minVa = Long.MAX_VALUE
        var maxVa = 0L
        var totalLoadMem = 0L

        if (elfOffset >= 0 && elfOffset + 64 <= readBytes) {
            val is64 = sample[elfOffset + 4].toInt() == 2
            elfType = describeElfType(readU16Le(sample, elfOffset + 16))
            elfMachine = describeMachine(readU16Le(sample, elfOffset + 18))
            if (is64) {
                val entry = readU64Le(sample, elfOffset + 24)
                val phOff = readU64Le(sample, elfOffset + 32)
                val phEntSize = readU16Le(sample, elfOffset + 54)
                phNum = readU16Le(sample, elfOffset + 56)
                entryHex = String.format(Locale.US, "0x%X", entry)

                if (phEntSize >= 56 && phOff > 0L && phOff < readBytes.toLong()) {
                    val basePh = elfOffset + phOff.toInt()
                    val count = phNum.coerceAtMost(64)
                    for (i in 0 until count) {
                        val off = basePh + i * phEntSize
                        if (off < 0 || off + 56 > readBytes) break
                        val pType = readU32Le(sample, off)
                        val pFlags = readU32Le(sample, off + 4)
                        val pOffset = readU64Le(sample, off + 8)
                        val pVaddr = readU64Le(sample, off + 16)
                        val pFilesz = readU64Le(sample, off + 32).coerceAtLeast(0L)
                        val pMemsz = readU64Le(sample, off + 40).coerceAtLeast(0L)
                        val pAlign = readU64Le(sample, off + 48).coerceAtLeast(0L)
                        rawPhdrs.add(RawPhdr(i, pType, pFlags, pOffset, pVaddr, pFilesz, pMemsz, pAlign))
                        parsedSegments.add(
                            ElfSegmentInfo(describePhType(pType), formatPhFlags(pFlags), pVaddr, pMemsz, pFilesz, pAlign)
                        )
                        if (pType == 1 && pMemsz > 0L) {
                            if (pVaddr < minVa) minVa = pVaddr
                            val endVa = pVaddr + pMemsz
                            if (endVa > maxVa) maxVa = endVa
                            totalLoadMem += pMemsz
                        }
                    }
                }
            } else {
                entryHex = String.format(Locale.US, "0x%X", readU32Le(sample, elfOffset + 24).toLong() and 0xFFFFFFFFL)
                phNum = readU16Le(sample, elfOffset + 44)
            }
        }

        // Parse PT_DYNAMIC and PT_SCE_DYNLIBDATA from actual file segments (works for FSELF + ELF64)
        val modulesSet = LinkedHashSet<String>()
        if (file != null && rawPhdrs.isNotEmpty()) {
            val dynPh = rawPhdrs.firstOrNull { it.pType == 2 }
            if (dynPh != null) {
                readSegmentBytesFromFile(file, sizeBytes, isSelf, selfSegs, dynPh)?.let { dynBytes ->
                    val (t, n) = countDynamicTags(dynBytes)
                    dynTagCount = t
                    sceNeededCount = n
                }
            }
            val dynlibPh = rawPhdrs.firstOrNull { it.pType == 0x61000000 }
            if (dynlibPh != null) {
                readSegmentBytesFromFile(file, sizeBytes, isSelf, selfSegs, dynlibPh)?.let { dynlibBytes ->
                    modulesSet.addAll(extractModuleNames(dynlibBytes, dynlibBytes.size))
                }
            }
        }
        if (modulesSet.isEmpty()) {
            modulesSet.addAll(extractModuleNames(sample, readBytes))
        }

        if (minVa == Long.MAX_VALUE) minVa = 0L
        return Ps4BinaryInfo(
            name, file?.absolutePath, iconPath, sizeBytes, crcHex, formatLabel, magicHex,
            elfType, elfMachine, entryHex, phNum, selfSegments, dynTagCount, sceNeededCount,
            minVa, maxVa, totalLoadMem, parsedSegments, sfoTitle, sfoTitleId,
            modulesSet.toList()
        )
    }

    fun inspectFile(
        file: File,
        sfoTitle: String? = null,
        sfoTitleId: String? = null,
        iconPath: String? = null
    ): Ps4BinaryInfo {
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
        return parseBytes(file.name, file, iconPath, size, sample, read, sfoTitle, sfoTitleId)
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

    private fun inspectUnpackedGameDir(dir: File): Ps4BinaryInfo? {
        if (!dir.exists() || !dir.isDirectory) return null
        val eboot = findChildIgnoreCase(dir, "eboot.bin")
        if (eboot == null || !eboot.isFile) return null
        val sceSysDir = findChildIgnoreCase(dir, "sce_sys")
        val sfoFile = if (sceSysDir != null && sceSysDir.isDirectory) {
            findChildIgnoreCase(sceSysDir, "param.sfo")
        } else {
            findChildIgnoreCase(dir, "param.sfo")
        }
        val iconFile = if (sceSysDir != null && sceSysDir.isDirectory) {
            findChildIgnoreCase(sceSysDir, "icon0.png")
        } else {
            findChildIgnoreCase(dir, "icon0.png")
        }
        val iconPath = if (iconFile != null && iconFile.isFile) iconFile.absolutePath else null
        val sfo = if (sfoFile != null && sfoFile.isFile && sfoFile.length() in 20L..(1024L * 1024L)) {
            try { ParamSfoParser.parse(sfoFile.readBytes()) } catch (_: Exception) { null }
        } else null
        return inspectFile(eboot, sfo?.title, sfo?.titleId, iconPath)
            .copy(name = "${dir.name}/${eboot.name}")
    }

    fun scanUnpackedGames(gamesRoot: File): List<Ps4BinaryInfo> {
        if (!gamesRoot.exists() || !gamesRoot.isDirectory) return emptyList()
        val found = mutableListOf<Ps4BinaryInfo>()
        inspectUnpackedGameDir(gamesRoot)?.let { found.add(it) }
        val folders = gamesRoot.listFiles()?.filter { it.isDirectory } ?: emptyList()
        for (dir in folders) {
            inspectUnpackedGameDir(dir)?.let { found.add(it) }
        }
        return found.distinctBy { it.filePath ?: it.name }.sortedBy { it.name.lowercase() }
    }
}
