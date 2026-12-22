package app.cablegram.data

import java.util.Locale

/**
 * A subtitle as the TV reports it to the phone's Subtitles screen (`subtitle` and `subtitle_tracks` in the playback
 * report). [kind] is "cablegram" (a saved subtitle the app draws), "embedded" (a track inside the video file) or "off".
 * [key] names an embedded track for its saved timing fix; [text] is false for picture subtitles, whose look cannot change.
 */
data class ReportedSubtitle(
    val kind: String,
    val id: String? = null,
    val key: String? = null,
    val language: String? = null,
    val label: String? = null,
    val text: Boolean? = null,
    /** The timing fix applied to it now (the saved one plus the phone's live shift), on the current subtitle only. */
    val delayMs: Long? = null,
)

/** A track inside the video file, as the player lists it. */
data class EmbeddedSubtitleTrack(val id: Int, val label: String, val language: String?, val text: Boolean)

/**
 * The key a timing fix for a track inside the file is saved under: its language and its place among the file's tracks
 * in that language ("en:1", "en:2", "und:1"). Every TV app builds it the same way (tv-web `subtitleTrackKeys`), so a fix
 * made while watching on one TV is used by the others.
 */
object EmbeddedSubtitleKeys {
    /** Two-letter code, ISO 639-2 codes (terminology and bibliographic) and English name; tv-web has the same table. */
    private val table = listOf(
        "en eng English", "fa fas per Persian", "ar ara Arabic", "de deu ger German", "fr fra fre French",
        "es spa Spanish", "it ita Italian", "pt por Portuguese", "ru rus Russian", "tr tur Turkish", "nl nld dut Dutch",
        "sv swe Swedish", "no nor Norwegian", "nb nob Bokmål", "da dan Danish", "fi fin Finnish", "pl pol Polish",
        "cs ces cze Czech", "sk slk slo Slovak", "hu hun Hungarian", "ro ron rum Romanian", "bg bul Bulgarian",
        "el ell gre Greek", "he heb Hebrew", "hi hin Hindi", "ur urd Urdu", "bn ben Bengali", "zh zho chi Chinese",
        "ja jpn Japanese", "ko kor Korean", "th tha Thai", "vi vie Vietnamese", "id ind Indonesian", "ms msa may Malay",
        "uk ukr Ukrainian", "hr hrv Croatian", "sr srp Serbian", "sl slv Slovenian", "et est Estonian", "lv lav Latvian",
        "lt lit Lithuanian", "ku kur Kurdish", "ps pus Pashto", "hy hye arm Armenian", "ka kat geo Georgian",
        "az aze Azerbaijani", "sq sqi alb Albanian", "mk mkd mac Macedonian", "is isl ice Icelandic", "ca cat Catalan",
        "eu eus baq Basque", "gl glg Galician", "ta tam Tamil", "te tel Telugu", "ml mal Malayalam", "tl tgl Tagalog",
    ).map { it.split(' ') }
    private val codes: Map<String, String> = table.flatMap { row -> row.dropLast(1).map { it to row[0] } + (row.last().lowercase(Locale.ROOT) to row[0]) }.toMap()

    /** A two-letter code where one is known ("eng", "English", "en-US" → "en"), another code as given, otherwise "und". */
    fun language(raw: String?): String {
        val v = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return "und"
        codes[v]?.let { return it }
        val base = v.substringBefore('-').substringBefore('_')
        return codes[base] ?: base.takeIf { it.length in 2..3 && it.all { c -> c in 'a'..'z' } && it != "und" } ?: "und"
    }

    /** Keys for [languages], one per track, in the order the file lists them. */
    fun keys(languages: List<String?>): List<String> {
        val seen = mutableMapOf<String, Int>()
        return languages.map { raw ->
            val code = language(raw)
            val n = (seen[code] ?: 0) + 1
            seen[code] = n
            "$code:${n.coerceAtMost(99)}"
        }
    }
}
