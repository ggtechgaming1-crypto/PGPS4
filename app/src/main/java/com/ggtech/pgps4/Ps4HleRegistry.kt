package com.ggtech.pgps4

data class HleModuleReport(
    val totalDetected: Int,
    val grouped: Map<String, List<String>>
) {
    fun summaryLine(): String {
        if (totalDetected == 0) return "No .sprx/.prx imports detected in header sample"
        return grouped.entries.joinToString(" | ") { (cat, list) -> "$cat:${list.size}" }
    }
}

object Ps4HleRegistry {

    private fun classifyModule(rawName: String): String {
        val n = rawName.lowercase()
        return when {
            n.contains("kernel") || n.contains("libc") || n.contains("sysmodule") || n.contains("posix") || n.contains("fios") -> "Kernel/Libc"
            n.contains("gnm") || n.contains("videoout") || n.contains("ajm") || n.contains("vdec") || n.contains("jpeg") || n.contains("png") -> "GPU/Video"
            n.contains("pad") || n.contains("ime") || n.contains("move") || n.contains("mouse") -> "Input"
            n.contains("audio") || n.contains("ngs") || n.contains("voice") -> "Audio"
            n.contains("net") || n.contains("http") || n.contains("ssl") || n.contains("np") || n.contains("rtc") -> "Net/NP"
            n.contains("systemservice") || n.contains("userservice") || n.contains("savedata") || n.contains("dialog") || n.contains("appcontent") -> "System/Save"
            else -> "Game/Other"
        }
    }

    fun analyzeModules(modules: List<String>): HleModuleReport {
        val map = LinkedHashMap<String, MutableList<String>>()
        for (mod in modules) {
            val cat = classifyModule(mod)
            map.getOrPut(cat) { mutableListOf() }.add(mod)
        }
        return HleModuleReport(
            totalDetected = modules.size,
            grouped = map
        )
    }
}
