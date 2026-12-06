package com.ggtech.pgps4

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale

data class PkgEntryInfo(
    val id: Int,
    val knownName: String,
    val offset: Long,
    val size: Long
) {
    fun idHex(): String = String.format(Locale.US, "0x%08X", id)
}

data class PkgInfo(
    val name: String,
    val filePath: String?,
    val sizeBytes: Long,
    val magicHex: String,
    val isCntPkg: Boolean,
    val isTruncatedHeader: Boolean,
    val headerFlags: Int,
    val entryCount: Int,
    val tableOffset: Long,
    val bodyOffset: Long,
    val bodySize: Long,
    val tableOffsetInBounds: Boolean,
    val contentId: String?,
    val detectedTitleId: String?,
    val sfoTitle: String?,
    val sfoAppVer: String?,
    val sfoCategory: String?,
    val sfoSystemVer: String?,
    val parsedEntries: List<PkgEntryInfo>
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

object PkgInspector {
    // PlayStation 4 PKG container magic is 0x7F434E54 ("\x7FCNT")
    private const val PKG_MAGIC_CNT = 0x7F434E54
    private val CUSA_REGEX = Regex("CUSA\\d{5}")

    private val KNOWN_ENTRY_NAMES = mapOf(
        0x00000001 to "digests",
        0x00000010 to "entry_keys",
        0x00000020 to "image_key",
        0x00000080 to "general_digests",
        0x00000100 to "metas",
        0x00000200 to "entry_names",
        0x00000400 to "license.dat",
        0x00000401 to "license.info",
        0x00000402 to "nptitle.dat",
        0x00000403 to "npbind.dat",
        0x00000404 to "selfinfo.dat",
        0x00000406 to "imageinfo.dat",
        0x00000407 to "targetdeltainfo.dat",
        0x00000408 to "origin_deltainfo.dat",
        0x00000409 to "psreserved.dat",
        0x00001000 to "param.sfo",
        0x00001001 to "playgo-chunk.dat",
        0x00001002 to "playgo-chunk.sha",
        0x00001003 to "playgo-manifest.xml",
        0x00001004 to "pronunciation.xml",
        0x00001005 to "pronunciation.sig",
        0x00001006 to "pic1.png",
        0x00001200 to "icon0.png",
        0x00001220 to "pic0.png",
        0x00001240 to "snd0.at9",
        0x00001260 to "changeinfo.xml"
    )

    private val EXTRACTABLE_META_IDS = setOf(
        0x00001000, // param.sfo
        0x00001003, // playgo-manifest.xml
        0x00001004, // pronunciation.xml
        0x00001006, // pic1.png
        0x00001200, // icon0.png
        0x00001220, // pic0.png
        0x00001260  // changeinfo.xml
    )

    private data class ParsedHeader(
        val magicHex: String,
        val flags: Int,
        val entryCount: Int,
        val tableOffset: Long,
        val bodyOffset: Long,
        val bodySize: Long,
        val contentId: String?,
        val isCnt: Boolean,
        val isTruncated: Boolean
    )

    private fun extractAsciiContentId(header: ByteArray, readBytes: Int): String? {
        if (readBytes < 0x64) return null
        val sb = StringBuilder()
        for (i in 0x40 until 0x64) {
            val b = header[i].toInt() and 0xFF
            if (b == 0) break
            if (b in 0x20..0x7E) {
                sb.append(b.toChar())
            }
        }
        val value = sb.toString().trim()
        return if (value.length >= 9) value else null
    }

    private fun extractTitleId(sample: ByteArray, readBytes: Int, contentId: String?): String? {
        if (contentId != null) {
            val fromCid = CUSA_REGEX.find(contentId)?.value
            if (fromCid != null) return fromCid
        }
        if (readBytes <= 0) return null
        val text = String(sample, 0, readBytes, StandardCharsets.ISO_8859_1)
        return CUSA_REGEX.find(text)?.value
    }

    private fun parseHeader(header: ByteArray, readBytes: Int): ParsedHeader {
        if (readBytes <= 0) {
            return ParsedHeader("0x00000000", 0, 0, 0L, 0L, 0L, null, isCnt = false, isTruncated = false)
        }
        if (readBytes < 4) {
            return ParsedHeader("0x00000000", 0, 0, 0L, 0L, 0L, null, isCnt = false, isTruncated = true)
        }
        val bb = ByteBuffer.wrap(header, 0, readBytes).order(ByteOrder.BIG_ENDIAN)
        val magic = bb.getInt(0)
        val isCnt = (magic == PKG_MAGIC_CNT)
        val flags = if (readBytes >= 8) bb.getInt(4) else 0
        // Standard PS4 CNT header offsets: 0x10 = entry_count, 0x18 = table_offset, 0x20 = body_offset, 0x28 = body_size
        val entries = if (readBytes >= 0x14) bb.getInt(0x10).coerceAtLeast(0) else 0
        val tableOff = if (readBytes >= 0x1C) (bb.getInt(0x18).toLong() and 0xFFFFFFFFL) else 0L
        val bodyOff = if (readBytes >= 0x28) bb.getLong(0x20).coerceAtLeast(0L) else 0L
        val bodySz = if (readBytes >= 0x30) bb.getLong(0x28).coerceAtLeast(0L) else 0L
        val cid = if (isCnt) extractAsciiContentId(header, readBytes) else null

        return ParsedHeader(
            magicHex = String.format(Locale.US, "0x%08X", magic),
            flags = flags,
            entryCount = entries,
            tableOffset = tableOff,
            bodyOffset = bodyOff,
            bodySize = bodySz,
            contentId = cid,
            isCnt = isCnt,
            isTruncated = false
        )
    }

    private fun isOffsetInBounds(offset: Long, fileSize: Long): Boolean {
        if (fileSize <= 0L || offset <= 0L) return false
        return offset < fileSize
    }

    private fun readEntryTableAndSfo(
        file: File,
        tableOffset: Long,
        entryCount: Int,
        fileSize: Long
    ): Pair<List<PkgEntryInfo>, ParamSfoData?> {
        if (tableOffset <= 0L || entryCount <= 0 || tableOffset >= fileSize) {
            return Pair(emptyList(), null)
        }
        val maxToRead = entryCount.coerceAtMost(256)
        val tableBytesSize = maxToRead * 32
        if (tableOffset + tableBytesSize > fileSize) {
            return Pair(emptyList(), null)
        }
        val entries = mutableListOf<PkgEntryInfo>()
        var sfoData: ParamSfoData? = null

        try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(tableOffset)
                val tableBuf = ByteArray(tableBytesSize)
                raf.readFully(tableBuf)
                val bb = ByteBuffer.wrap(tableBuf).order(ByteOrder.BIG_ENDIAN)

                var sfoEntry: PkgEntryInfo? = null
                for (i in 0 until maxToRead) {
                    val base = i * 32
                    val id = bb.getInt(base)
                    val dataOffset = bb.getInt(base + 16).toLong() and 0xFFFFFFFFL
                    val dataSize = bb.getInt(base + 20).toLong() and 0xFFFFFFFFL
                    val knownName = KNOWN_ENTRY_NAMES[id] ?: String.format(Locale.US, "entry_0x%08X", id)
                    val entry = PkgEntryInfo(
                        id = id,
                        knownName = knownName,
                        offset = dataOffset,
                        size = dataSize
                    )
                    entries.add(entry)
                    if (id == 0x00001000 && sfoEntry == null) {
                        sfoEntry = entry
                    }
                }

                if (sfoEntry != null &&
                    sfoEntry.size in 20L..(1024L * 1024L) &&
                    sfoEntry.offset > 0L &&
                    sfoEntry.offset + sfoEntry.size <= fileSize
                ) {
                    raf.seek(sfoEntry.offset)
                    val sfoBytes = ByteArray(sfoEntry.size.toInt())
                    raf.readFully(sfoBytes)
                    sfoData = ParamSfoParser.parse(sfoBytes)
                }
            }
        } catch (_: Exception) {
        }

        return Pair(entries, sfoData)
    }

    fun extractUnencryptedEntries(pkgFile: File, extractRoot: File): Result<Pair<File, Int>> {
        if (!pkgFile.exists() || !pkgFile.isFile) {
            return Result.failure(IllegalStateException("PKG file not found"))
        }
        val info = inspectFile(pkgFile)
        if (!info.isCntPkg || !info.tableOffsetInBounds || info.parsedEntries.isEmpty()) {
            return Result.failure(IllegalStateException("Valid PS4 CNT entry table not found"))
        }

        val folderKey = (info.detectedTitleId ?: pkgFile.nameWithoutExtension)
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val outDir = File(extractRoot, folderKey)
        if (!outDir.exists()) outDir.mkdirs()

        var extracted = 0
        return try {
            val fileSize = pkgFile.length()
            RandomAccessFile(pkgFile, "r").use { raf ->
                for (entry in info.parsedEntries) {
                    if (!EXTRACTABLE_META_IDS.contains(entry.id)) continue
                    if (entry.size <= 0L || entry.size > 32L * 1024L * 1024L) continue
                    if (entry.offset <= 0L || entry.offset + entry.size > fileSize) continue

                    val target = File(outDir, entry.knownName)
                    raf.seek(entry.offset)
                    val buffer = ByteArray(16384)
                    var remaining = entry.size
                    target.outputStream().use { out ->
                        while (remaining > 0L) {
                            val toRead = remaining.coerceAtMost(buffer.size.toLong()).toInt()
                            val n = raf.read(buffer, 0, toRead)
                            if (n <= 0) break
                            out.write(buffer, 0, n)
                            remaining -= n
                        }
                    }
                    extracted += 1
                }
            }
            Result.success(Pair(outDir, extracted))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun inspectFile(file: File): PkgInfo {
        val size = if (file.exists() && file.isFile) file.length().coerceAtLeast(0L) else 0L
        val sample = ByteArray(4096)
        var read = 0
        if (size > 0L) {
            try {
                file.inputStream().use { input ->
                    read = input.read(sample).coerceAtLeast(0)
                }
            } catch (_: Exception) {
            }
        }
        val parsed = parseHeader(sample, read)
        val inBounds = isOffsetInBounds(parsed.tableOffset, size)
        val (entries, sfo) = if (parsed.isCnt && inBounds) {
            readEntryTableAndSfo(file, parsed.tableOffset, parsed.entryCount, size)
        } else {
            Pair(emptyList(), null)
        }
        val titleId = sfo?.titleId ?: extractTitleId(sample, read, parsed.contentId)

        return PkgInfo(
            name = file.name,
            filePath = file.absolutePath,
            sizeBytes = size,
            magicHex = parsed.magicHex,
            isCntPkg = parsed.isCnt,
            isTruncatedHeader = parsed.isTruncated,
            headerFlags = parsed.flags,
            entryCount = parsed.entryCount,
            tableOffset = parsed.tableOffset,
            bodyOffset = parsed.bodyOffset,
            bodySize = parsed.bodySize,
            tableOffsetInBounds = inBounds,
            contentId = parsed.contentId,
            detectedTitleId = titleId,
            sfoTitle = sfo?.title,
            sfoAppVer = sfo?.appVer ?: sfo?.version,
            sfoCategory = sfo?.category,
            sfoSystemVer = sfo?.systemVerHex,
            parsedEntries = entries
        )
    }

    fun inspectUri(resolver: ContentResolver, uri: Uri, fallbackName: String): PkgInfo {
        var size = 0L
        try {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                val sizeCol = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeCol >= 0 && cursor.moveToFirst() && !cursor.isNull(sizeCol)) {
                    size = cursor.getLong(sizeCol).coerceAtLeast(0L)
                }
            }
        } catch (_: Exception) {
        }

        val sample = ByteArray(4096)
        var read = 0
        try {
            resolver.openInputStream(uri)?.use { input: InputStream ->
                read = input.read(sample).coerceAtLeast(0)
                if (size == 0L && read > 0) {
                    size = read.toLong()
                }
            }
        } catch (_: Exception) {
        }

        val parsed = parseHeader(sample, read)
        val titleId = extractTitleId(sample, read, parsed.contentId)
        return PkgInfo(
            name = fallbackName,
            filePath = null,
            sizeBytes = size,
            magicHex = parsed.magicHex,
            isCntPkg = parsed.isCnt,
            isTruncatedHeader = parsed.isTruncated,
            headerFlags = parsed.flags,
            entryCount = parsed.entryCount,
            tableOffset = parsed.tableOffset,
            bodyOffset = parsed.bodyOffset,
            bodySize = parsed.bodySize,
            tableOffsetInBounds = isOffsetInBounds(parsed.tableOffset, size),
            contentId = parsed.contentId,
            detectedTitleId = titleId,
            sfoTitle = null,
            sfoAppVer = null,
            sfoCategory = null,
            sfoSystemVer = null,
            parsedEntries = emptyList()
        )
    }
}
