package com.ggtech.pgps4

import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

data class OrbisNidEntry(
    val nid: String,
    val symbol: String,
    val subsystem: String
)

object Ps4NidResolver {

    private val ORBIS_NID_SUFFIX = byteArrayOf(
        0x51, 0x8D.toByte(), 0x64, 0xA6.toByte(),
        0x35, 0xDE.toByte(), 0xD8.toByte(), 0xC1.toByte(),
        0xE6.toByte(), 0xB0.toByte(), 0x39, 0xB1.toByte(),
        0xC3.toByte(), 0xE5.toByte(), 0x52, 0x30
    )

    private const val ORBIS_B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+-"

    private val CORE_PS4_APIS: List<Pair<String, String>> = listOf(
        "sceKernelUsleep" to "Kernel",
        "sceKernelGetProcessTime" to "Kernel",
        "sceKernelAllocateDirectMemory" to "Kernel",
        "sceKernelMapDirectMemory" to "Kernel",
        "sceKernelLoadStartModule" to "Kernel",
        "sceKernelCreateEqueue" to "Kernel",
        "sceKernelWaitEqueue" to "Kernel",
        "scePthreadCreate" to "Kernel",
        "scePthreadMutexInit" to "Kernel",
        "sceVideoOutOpen" to "VideoOut",
        "sceVideoOutRegisterBuffers" to "VideoOut",
        "sceVideoOutSubmitFlip" to "VideoOut",
        "sceVideoOutWaitVblank" to "VideoOut",
        "sceGnmSubmitCommandBuffers" to "GNM",
        "sceGnmSubmitAndFlipCommandBuffers" to "GNM",
        "sceGnmDrawIndex" to "GNM",
        "sceGnmWaitUntilSafeForRendering" to "GNM",
        "scePadInit" to "Pad",
        "scePadOpen" to "Pad",
        "scePadReadState" to "Pad",
        "sceAudioOutInit" to "AudioOut",
        "sceAudioOutOpen" to "AudioOut",
        "sceAudioOutOutput" to "AudioOut",
        "sceSysmoduleLoadModule" to "Sysmodule",
        "sceUserServiceInitialize" to "UserService",
        "sceUserServiceGetInitialUser" to "UserService",
        "sceSystemServiceHideSplashScreen" to "SystemService",
        "sceSaveDataInitialize3" to "SaveData",
        "sceSaveDataMount2" to "SaveData",
        "sceNetInit" to "Net",
        "sceNpCheckCallback" to "NP",
        "sceFiosInitialize" to "FIOS2"
    )

    val knownNidTable: List<OrbisNidEntry> by lazy {
        CORE_PS4_APIS.map { (sym, sub) ->
            OrbisNidEntry(nid = computeOrbisNid(sym), symbol = sym, subsystem = sub)
        }
    }

    fun computeOrbisNid(symbolName: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update(symbolName.toByteArray(StandardCharsets.US_ASCII))
        md.update(ORBIS_NID_SUFFIX)
        val digest = md.digest()
        val b = ByteArray(8)
        for (i in 0 until 8) {
            b[i] = digest[7 - i]
        }
        val sb = StringBuilder(11)
        appendB64Triple(sb, b[0].toInt() and 0xFF, b[1].toInt() and 0xFF, b[2].toInt() and 0xFF)
        appendB64Triple(sb, b[3].toInt() and 0xFF, b[4].toInt() and 0xFF, b[5].toInt() and 0xFF)
        val x6 = b[6].toInt() and 0xFF
        val x7 = b[7].toInt() and 0xFF
        sb.append(ORBIS_B64[(x6 ushr 2) and 0x3F])
        sb.append(ORBIS_B64[((x6 and 0x03) shl 4) or ((x7 ushr 4) and 0x0F)])
        sb.append(ORBIS_B64[(x7 and 0x0F) shl 2])
        return sb.toString()
    }

    private fun appendB64Triple(sb: StringBuilder, c0: Int, c1: Int, c2: Int) {
        sb.append(ORBIS_B64[(c0 ushr 2) and 0x3F])
        sb.append(ORBIS_B64[((c0 and 0x03) shl 4) or ((c1 ushr 4) and 0x0F)])
        sb.append(ORBIS_B64[((c1 and 0x0F) shl 2) or ((c2 ushr 6) and 0x03)])
        sb.append(ORBIS_B64[c2 and 0x3F])
    }

    fun scanFileForKnownNids(file: File): List<OrbisNidEntry> {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return emptyList()
        return try {
            // 1. Prefer decompressed PT_SCE_DYNLIBDATA segment (contains PS4 NID#lib#mod strings)
            val dynlib = Ps4ElfInspector.extractDynlibBytes(file)
            if (dynlib != null && dynlib.isNotEmpty()) {
                val dynText = String(dynlib, StandardCharsets.ISO_8859_1)
                val dynMatches = knownNidTable.filter { dynText.contains(it.nid) }
                if (dynMatches.isNotEmpty()) return dynMatches
            }

            // 2. Fallback: stream-scan raw file up to 8MB
            val found = LinkedHashSet<OrbisNidEntry>()
            val chunk = ByteArray(1024 * 1024)
            var scanned = 0L
            file.inputStream().use { input ->
                while (scanned < 8L * 1024L * 1024L) {
                    val n = input.read(chunk)
                    if (n <= 0) break
                    val text = String(chunk, 0, n, StandardCharsets.ISO_8859_1)
                    for (entry in knownNidTable) {
                        if (!found.contains(entry) && text.contains(entry.nid)) {
                            found.add(entry)
                        }
                    }
                    scanned += n
                }
            }
            found.toList()
        } catch (_: Exception) {
            emptyList()
        }
    }
}
