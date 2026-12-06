package com.ggtech.pgps4

import java.nio.charset.StandardCharsets
import java.util.Locale

data class ParamSfoData(
    val title: String?,
    val titleId: String?,
    val appVer: String?,
    val version: String?,
    val category: String?,
    val systemVerHex: String?,
    val entries: Map<String, String>
)

object ParamSfoParser {

    private fun readU16Le(data: ByteArray, offset: Int): Int {
        return (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readU32Le(data: ByteArray, offset: Int): Long {
        return (data[offset].toLong() and 0xFFL) or
            ((data[offset + 1].toLong() and 0xFFL) shl 8) or
            ((data[offset + 2].toLong() and 0xFFL) shl 16) or
            ((data[offset + 3].toLong() and 0xFFL) shl 24)
    }

    fun parse(bytes: ByteArray): ParamSfoData? {
        if (bytes.size < 20) return null
        // "\0PSF" magic
        if (bytes[0] != 0x00.toByte() ||
            bytes[1] != 0x50.toByte() ||
            bytes[2] != 0x53.toByte() ||
            bytes[3] != 0x46.toByte()
        ) {
            return null
        }

        val keyTableStart = readU32Le(bytes, 8).toInt()
        val dataTableStart = readU32Le(bytes, 12).toInt()
        val entryCount = readU32Le(bytes, 16).toInt().coerceIn(0, 512)

        if (keyTableStart < 20 || dataTableStart < keyTableStart || dataTableStart > bytes.size) {
            return null
        }

        val map = LinkedHashMap<String, String>()
        for (i in 0 until entryCount) {
            val idxOff = 20 + i * 16
            if (idxOff + 16 > bytes.size) break

            val keyRel = readU16Le(bytes, idxOff)
            val dataFmt = readU16Le(bytes, idxOff + 2)
            val dataLen = readU32Le(bytes, idxOff + 4).toInt()
            val dataRel = readU32Le(bytes, idxOff + 12).toInt()

            val keyAbs = keyTableStart + keyRel
            if (keyAbs < 0 || keyAbs >= bytes.size) continue
            var keyEnd = keyAbs
            while (keyEnd < bytes.size && bytes[keyEnd] != 0.toByte()) {
                keyEnd++
            }
            val key = String(bytes, keyAbs, keyEnd - keyAbs, StandardCharsets.UTF_8).trim()
            if (key.isEmpty()) continue

            val valAbs = dataTableStart + dataRel
            if (valAbs < 0 || valAbs >= bytes.size) continue

            val valueStr = when (dataFmt) {
                0x0404 -> {
                    if (valAbs + 4 <= bytes.size) {
                        val v = readU32Le(bytes, valAbs)
                        String.format(Locale.US, "0x%08X", v)
                    } else {
                        ""
                    }
                }
                0x0204, 0x0004 -> {
                    val safeLen = dataLen.coerceAtLeast(0).coerceAtMost(bytes.size - valAbs)
                    var strEnd = valAbs
                    val limit = valAbs + safeLen
                    while (strEnd < limit && bytes[strEnd] != 0.toByte()) {
                        strEnd++
                    }
                    String(bytes, valAbs, strEnd - valAbs, StandardCharsets.UTF_8).trim()
                }
                else -> ""
            }

            if (valueStr.isNotEmpty()) {
                map[key] = valueStr
            }
        }

        return ParamSfoData(
            title = map["TITLE"],
            titleId = map["TITLE_ID"],
            appVer = map["APP_VER"],
            version = map["VERSION"],
            category = map["CATEGORY"],
            systemVerHex = map["SYSTEM_VER"],
            entries = map
        )
    }
}
