package com.ggtech.pgps4

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

data class PkgInfo(
    val name: String,
    val sizeBytes: Long,
    val magicHex: String,
    val isCntPkg: Boolean,
    val headerVersion: Int,
    val entryCount: Int
) {
    fun formattedSize(): String {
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

    private fun parseHeader(header: ByteArray, readBytes: Int): Triple<String, Pair<Int, Int>, Boolean> {
        if (readBytes < 4) {
            return Triple("0x00000000", Pair(0, 0), false)
        }
        val magic = ByteBuffer.wrap(header, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        val isCnt = (magic == PKG_MAGIC_CNT)
        val version = if (readBytes >= 8) {
            ByteBuffer.wrap(header, 4, 4).order(ByteOrder.BIG_ENDIAN).int
        } else {
            0
        }
        val entries = if (readBytes >= 16) {
            ByteBuffer.wrap(header, 12, 4).order(ByteOrder.BIG_ENDIAN).int
        } else {
            0
        }
        return Triple(String.format(Locale.US, "0x%08X", magic), Pair(version, entries), isCnt)
    }

    fun inspectFile(file: File): PkgInfo {
        val size = if (file.exists()) file.length() else 0L
        val header = ByteArray(16)
        var read = 0
        try {
            file.inputStream().use { input ->
                read = input.read(header).coerceAtLeast(0)
            }
        } catch (_: Exception) {
        }
        val (magicHex, meta, isCnt) = parseHeader(header, read)
        return PkgInfo(
            name = file.name,
            sizeBytes = size,
            magicHex = magicHex,
            isCntPkg = isCnt,
            headerVersion = meta.first,
            entryCount = meta.second
        )
    }

    fun inspectUri(resolver: ContentResolver, uri: Uri, fallbackName: String): PkgInfo {
        var size = 0L
        val header = ByteArray(16)
        var read = 0
        try {
            resolver.openInputStream(uri)?.use { input: InputStream ->
                read = input.read(header).coerceAtLeast(0)
                var totalRead = read.toLong()
                val skipBuf = ByteArray(8192)
                while (true) {
                    val n = input.read(skipBuf)
                    if (n <= 0) break
                    totalRead += n
                }
                size = totalRead
            }
        } catch (_: Exception) {
        }
        val (magicHex, meta, isCnt) = parseHeader(header, read)
        return PkgInfo(
            name = fallbackName,
            sizeBytes = size,
            magicHex = magicHex,
            isCntPkg = isCnt,
            headerVersion = meta.first,
            entryCount = meta.second
        )
    }
}
