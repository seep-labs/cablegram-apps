package app.cablegram.telegram

// Shared by apps/android-phone and apps/android-tv (CAB-60). Keep both copies identical.

/**
 * #245: the details a library channel post gives for its title, read from a caption laid out as a card (see
 * [ChannelHints.card]). Only fields recognised for sure; the server uses them before its cache and TMDB.
 */
data class TgCard(
    val title: String,
    val year: Int? = null,
    val genres: List<String> = emptyList(),
    val runtimeMinutes: Int? = null,
    val overview: String? = null,
)

/** A TMDB title named for one library video: [uniqueId] is the video's Telegram file id (file_unique_id). */
data class TgTmdbHint(
    val uniqueId: String,
    val tmdbType: String,
    val tmdbId: Int,
    val season: Int? = null,
    val episode: Int? = null,
    val card: TgCard? = null,
    /** #245: the library channel message whose photo is the title's poster (a photo post with the reference). */
    val posterMessageId: Long? = null,
)

/**
 * CAB-60: TMDB references in the library channel. A message that mentions a library video as `#<file_unique_id>` and
 * names one TMDB title (`#movie_<id>`, `#tv_<id>`, `#tv_<id>_s02e03`, or a themoviedb.org link) describes that video,
 * and so does a TMDB reference in the video's own caption. Bots and people both post these; nothing here depends on
 * who did or on how the message is laid out. Several different titles in one message are ambiguous and ignored.
 */
object ChannelHints {
    private data class Reference(val type: String, val id: Int, val season: Int?, val episode: Int?)

    private val tag = Regex("""#(movie|tv)_(\d{1,10})(?:_s(\d{1,4})e(\d{1,5}))?(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE)
    private val link = Regex(
        """themoviedb\.org/(movie|tv)/(\d{1,10})(?:-[^\s/?#]*)?(?:/season/(\d{1,4})(?:/episode/(\d{1,5}))?)?""",
        RegexOption.IGNORE_CASE,
    )
    private val mention = Regex("""#([A-Za-z0-9_-]{8,64})""")
    private val headline = Regex("""^(.{1,300}?)\s*\((\d{4})\)$""")
    private val yearLine = Regex("""^Year:\s*(\d{4})$""", RegexOption.IGNORE_CASE)
    private val genresLine = Regex("""^Genres?:\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val runtimeLine = Regex("""^Runtime:\s*(\d{1,4})\s*min(?:utes?)?\.?$""", RegexOption.IGNORE_CASE)
    private val anyLabel = Regex("""^[\p{L} ]{2,24}:\s""")
    private val url = Regex("""https?://""", RegexOption.IGNORE_CASE)

    /**
     * #245: a caption laid out as a card, as bots post them with the poster:
     * ```
     * Once Upon a Time in... Hollywood (2019)
     * #movie_466272
     * video_id: #AgAD1BIAAnLgWFM
     * Year: 2019
     * Genres: Comedy, Drama, Thriller
     * Runtime: 162 min
     * <summary>
     * https://www.themoviedb.org/movie/466272
     * ```
     * A card starts with "Title (Year)" and has at least one of the Year, Genres or Runtime lines. The summary is the
     * plain text left over: no tag, link or "Label:" line. Anything else isn't a card, and nothing is guessed.
     */
    fun card(text: String): TgCard? {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val head = lines.firstOrNull()?.let(headline::matchEntire) ?: return null
        val title = head.groupValues[1].trim()
        if (title.isEmpty() || title.startsWith("#") || url.containsMatchIn(title)) return null
        val headYear = head.groupValues[2].toInt()
        var year: Int? = null
        var genres: List<String>? = null
        var runtime: Int? = null
        val summary = mutableListOf<String>()
        for (line in lines.drop(1)) {
            val y = yearLine.matchEntire(line)
            val g = genresLine.matchEntire(line)
            val r = runtimeLine.matchEntire(line)
            when {
                y != null -> year = y.groupValues[1].toInt()
                g != null -> genres = g.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() && it.length <= 60 }.take(12)
                r != null -> runtime = r.groupValues[1].toInt().takeIf { it in 1..1500 }
                line.contains('#') || url.containsMatchIn(line) || anyLabel.containsMatchIn(line) -> Unit
                else -> summary += line
            }
        }
        if (year == null && genres == null && runtime == null) return null
        // The headline and the Year line disagreeing means the layout isn't what we think.
        if (year != null && year != headYear) return null
        return TgCard(
            title = title.take(300),
            year = headYear.takeIf { it in 1870..2100 },
            genres = genres.orEmpty(),
            runtimeMinutes = runtime,
            overview = summary.joinToString("\n").take(4000).ifEmpty { null },
        )
    }

    private fun reference(text: String): Reference? {
        val found = (tag.findAll(text) + link.findAll(text)).mapNotNull { m ->
            val (type, id, season, episode) = m.destructured
            val tmdbId = id.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val tv = type.equals("tv", ignoreCase = true)
            Reference(
                if (tv) "tv" else "movie", tmdbId,
                season.toIntOrNull()?.takeIf { tv && episode.isNotEmpty() },
                episode.toIntOrNull()?.takeIf { tv && season.isNotEmpty() },
            )
        }.toSet()
        // The same title written twice (a tag and a link) is one; two different titles are a guess not worth making.
        val titles = found.map { it.type to it.id }.toSet()
        if (titles.size != 1) return null
        return found.firstOrNull { it.season != null } ?: found.first()
    }

    /** The hints in [message] for videos in [known] (file ids); other hashtags are never sent anywhere. */
    fun from(message: TgMessage, known: Set<String>): List<TgTmdbHint> {
        val text = message.text.ifBlank { message.video?.caption.orEmpty() }
        val ref = reference(text) ?: return emptyList()
        val ids = linkedSetOf<String>()
        message.video?.file?.uniqueId?.takeIf { it.isNotEmpty() }?.let { ids += it }
        mention.findAll(text).map { it.groupValues[1] }.filter { it in known }.forEach { ids += it }
        val card = card(text)
        val poster = message.messageId.takeIf { message.photo }
        return ids.map { TgTmdbHint(it, ref.type, ref.id, ref.season, ref.episode, card, poster) }
    }
}
