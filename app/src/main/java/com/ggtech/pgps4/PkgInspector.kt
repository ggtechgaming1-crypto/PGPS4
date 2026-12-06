package com.ggtech.pgps4

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale

data class PkgInfo(
    val name: String,
    val sizeBytes: Long,
    val magicHex: String,
    val isCntPkg: Boolean,
    val isTruncatedHeader: Boolean,
    val headerVersion: Int,
    val headerFlags: Int,
    val entryCount: Int,
    val tableOffset: Long,
    val tableOffsetInBounds: Boolean,
    val detectedTitleId: String?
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
    // PlayStation PKG container magic is 0x7F434E54 ("\x7FCNT")
    private const val PKG_MAGIC_CNT = 0x7F434E54
    private val CUSA_REGEX = Regex("CUSA\\d{5}")

    private data class ParsedHeader(
        val magicHex: String,
        val version: Int,
        val flags: Int,
        val entryCount: Int,
        val tableOffset: Long,
        val isCnt: Boolean,
        val isTruncated: Boolean
    )

    private fun extractTitleId(sample: ByteArray, readBytes: Int): String? {
        if (readBytes <= 0) return null
        val text = String(sample, 0, readBytes, StandardCharsets.ISO_8859_1)
        return CUSA_REGEX.find(text)?.value
    }

    private fun parseHeader(header: ByteArray, readBytes: Int): ParsedHeader {
        if (readBytes <= 0) {
            return ParsedHeader("0x00000000", 0, 0, 0, 0L, isCnt = false, isTruncated = false)
        }
        if (readBytes < 4) {
            return ParsedHeader("0x00000000", 0, 0, 0, 0L, isCnt = false, isTruncated = true)
        }
        val magic = ByteBuffer.wrap(header, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        val isCnt = (magic == PKG_MAGIC_CNT)
        val version = if (readBytes >= 8) {
            ByteBuffer.wrap(header, 4, 4).order(ByteOrder.BIG_ENDIAN).int
        } else {
            0
        }
        val flags = if (readBytes >= 12) {
            ByteBuffer.wrap(header, 8, 4).order(ByteOrder.BIG_ENDIAN).int
        } else {
            0
        }
        val entries = if (readBytes >= 16) {
            ByteBuffer.wrap(header, 12, 4).order(ByteOrder.BIG_ENDIAN).int
        } else {
            0
        }
        val tableOff = if (readBytes >= 24) {
            ByteBuffer.wrap(header, 16, 8).order(ByteOrder.BIG_ENDIAN).long
        } else {
            0L
        }
        return ParsedHeader(
            magicHex = String.format(Locale.US, "0x%08X", magic),
            version = version,
            flags = flags,
            entryCount = entries,
            tableOffset = tableOff,
            isCnt = isCnt,
            isTruncated = false
        )
    }

    private fun isOffsetInBounds(offset: Long, fileSize: Long): Boolean {
        if (fileSize <= 0L || offset <= 0L) return false
        return offset < fileSize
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
        val titleId = extractTitleId(sample, read)
        val parsed = parseHeader(sample, read)
        return PkgInfo(
            name = file.name,
            sizeBytes = size,
            magicHex = parsed.magicHex,
            isCntPkg = parsed.isCnt,
            isTruncatedHeader = parsed.isTruncated,
            headerVersion = parsed.version,
            headerFlags = parsed.flags,
            entryCount = parsed.entryCount,
            tableOffset = parsed.tableOffset,
            tableOffsetInBounds = isOffsetInBounds(parsed.tableOffset, size),
            detectedTitleId = titleId
        )
    }

    fun inspectUri(resolver: ContentResolver, uri: Uri, fallbackName: String): PkgInfo {
        var size = 0L
        val sample = ByteArray(4096)
        var read = 0
        try {
            resolver.openInputStream(uri)?.use { input: InputStream ->
                read = input.read(sample).coerceAtLeast(0)
                var totalRead = read.toLong()
                val skipBuf = ByteArray(8192)
                while (true) {
                    val n = input.read(skipBuf)
                    if (n <= 0) break
                    totalRead += n
                }
                size = totalRead.coerceAtLeast(0L)
            }
        } catch (_: Exception) {
        }
        val titleId = extractTitleId(sample, read)
        val parsed = parseHeader(sample, read)
        return PkgInfo(
            name = fallbackName,
            sizeBytes = size,
            magicHex = parsed.magicHex,
            isCntPkg = parsed.isCnt,
            isTruncatedHeader = parsed.isTruncated,
            headerVersion = parsed.version,
            headerFlags = parsed.flags,
            entryCount = parsed.entryCount,
            tableOffset = parsed.tableOffset,
            tableOffsetInBounds = isOffsetInBounds(parsed.tableOffset, size),
            detectedTitleId = titleId
        )
    }
}
