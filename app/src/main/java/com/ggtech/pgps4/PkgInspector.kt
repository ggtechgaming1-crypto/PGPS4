package com.ggtech.pgps4

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

data class PkgInfo(
    val name: String,
    val sizeBytes: Long,
    val magicHex: String,
    val isCntPkg: Boolean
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

    fun inspectFile(file: File): PkgInfo {
        val size = if (file.exists()) file.length() else 0L
        var magic = 0
        try {
            file.inputStream().use { input ->
                val buf = ByteArray(4)
                val read = input.read(buf)
                if (read == 4) {
                    magic = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN).int
                }
            }
        } catch (_: Exception) {
        }
        return PkgInfo(
            name = file.name,
            sizeBytes = size,
            magicHex = String.format(Locale.US, "0x%08X", magic),
            isCntPkg = (magic == PKG_MAGIC_CNT)
        )
    }

    fun inspectUri(resolver: ContentResolver, uri: Uri, fallbackName: String): PkgInfo {
        var size = 0L
        var magic = 0
        try {
            resolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(4)
                val read = input.read(buf)
                if (read == 4) {
                    magic = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN).int
                }
                var totalRead = read.coerceAtLeast(0).toLong()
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
        return PkgInfo(
            name = fallbackName,
            sizeBytes = size,
            magicHex = String.format(Locale.US, "0x%08X", magic),
            isCntPkg = (magic == PKG_MAGIC_CNT)
        )
    }
}
