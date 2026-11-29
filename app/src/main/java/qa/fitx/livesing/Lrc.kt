package qa.fitx.livesing

data class LrcLine(val timeMs: Long, val text: String)

/** Reads .lrc lyric files like "[01:23.45] line" (works with Tamil text). */
object Lrc {
    private val tag = Regex("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")

    fun parse(content: String): List<LrcLine> {
        val out = mutableListOf<LrcLine>()
        for (raw in content.removePrefix("﻿").lines()) {
            val tags = tag.findAll(raw).toList()
            if (tags.isEmpty()) continue
            val text = raw.substring(tags.last().range.last + 1).trim()
            for (m in tags) {
                val min = m.groupValues[1].toLong()
                val sec = m.groupValues[2].toLong()
                val fr = m.groupValues[3]
                val frac = when (fr.length) {
                    0 -> 0L
                    1 -> fr.toLong() * 100
                    2 -> fr.toLong() * 10
                    else -> fr.take(3).toLong()
                }
                out.add(LrcLine(min * 60000 + sec * 1000 + frac, text))
            }
        }
        return out.sortedBy { it.timeMs }
    }

    /** Index of the line being sung at [ms], or -1 before the first line. */
    fun indexAt(lines: List<LrcLine>, ms: Long): Int {
        var lo = 0
        var hi = lines.size - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (lines[mid].timeMs <= ms) { ans = mid; lo = mid + 1 } else hi = mid - 1
        }
        return ans
    }
}
