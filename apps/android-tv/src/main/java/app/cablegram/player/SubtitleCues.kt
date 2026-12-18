package app.cablegram.player

/** One timed line of a Cablegram subtitle, in milliseconds. */
data class SubtitleCue(val startMs: Long, val endMs: Long, val text: String)

/**
 * Cablegram subtitles (WebVTT, or SRT) drawn by the app instead of by LibVLC, so their look follows the profile's
 * [SubtitleStyle] at once (#241). Same rules as the TV web app's parser: styling tags are dropped, line breaks kept.
 */
object SubtitleCues {
    private val TIME = Regex("""(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})""")
    private val TAG = Regex("<[^>]*>")
    private val BLANK_LINES = Regex("\n{2,}")

    private fun millis(stamp: String): Long? {
        val m = TIME.find(stamp) ?: return null
        val (h, min, s, frac) = m.destructured
        return ((h.toLongOrNull() ?: 0L) * 3600 + min.toLong() * 60 + s.toLong()) * 1000 + (frac + "00").take(3).toLong()
    }

    fun parse(text: String): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        for (block in text.replace("\r\n", "\n").replace('\r', '\n').split(BLANK_LINES)) {
            val lines = block.split('\n')
            val at = lines.indexOfFirst { "-->" in it }
            if (at < 0) continue
            val (from, to) = lines[at].split("-->", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            val start = millis(from) ?: continue
            val end = millis(to) ?: continue
            val body = lines.drop(at + 1).joinToString("\n").replace(TAG, "")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").trim()
            if (body.isNotEmpty()) cues += SubtitleCue(start, end, body)
        }
        return cues.sortedBy { it.startMs }
    }

    /** The text showing at [timeMs]; overlapping cues are joined. Empty when nothing shows. */
    fun textAt(cues: List<SubtitleCue>, timeMs: Long): String {
        var lo = 0
        var hi = cues.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= timeMs) lo = mid + 1 else hi = mid
        }
        val out = ArrayDeque<String>()
        // Cues are short; look back a few in case an earlier, longer one still covers the time.
        var i = lo - 1
        while (i >= 0 && i >= lo - 8) {
            if (cues[i].endMs > timeMs) out.addFirst(cues[i].text)
            i--
        }
        return out.joinToString("\n")
    }
}
