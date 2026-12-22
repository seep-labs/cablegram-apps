package app.cablegram.telegram

import org.junit.Assert.assertEquals
import org.junit.Test

// Shared by apps/android-phone and apps/android-tv tests (CAB-60). Keep both copies identical.

class ChannelHintsTest {
    private val chat = -1004481882279L
    private val nickels = "AgADZR4AAh5DeFI"

    private fun note(text: String) = TgMessage(chat, 50, null, text)

    private fun video(unique: String, caption: String) = TgVideo(
        chatId = chat, messageId = 40, file = TgFile(1, 100, unique, 0, 0, 0, false), fileName = "N.2026.mkv",
        caption = caption, mimeType = "video/x-matroska", durationSeconds = 0, supportsStreaming = false, date = 0,
    )

    @Test
    fun `a reply naming a library video and a movie describes that video`() {
        val reply = note("✅ Video enrichment completed.\nvideo_id: #$nickels\n#movie_1313826")
        assertEquals(listOf(TgTmdbHint(nickels, "movie", 1313826)), ChannelHints.from(reply, setOf(nickels)))
    }

    @Test
    fun `a card with the same title as a tag and a link is one reference`() {
        val card = note("Nickels (2026)\n#movie_1313826\nvideo_id: #$nickels\nhttps://www.themoviedb.org/movie/1313826-nickels")
        assertEquals(listOf(TgTmdbHint(nickels, "movie", 1313826)), ChannelHints.from(card, setOf(nickels)))
    }

    @Test
    fun `episodes keep their season and episode, from a tag or a link`() {
        assertEquals(
            listOf(TgTmdbHint(nickels, "tv", 42, 2, 3)),
            ChannelHints.from(note("#$nickels #tv_42_s02e03"), setOf(nickels)),
        )
        assertEquals(
            listOf(TgTmdbHint(nickels, "tv", 1399, 1, 9)),
            ChannelHints.from(note("#$nickels https://www.themoviedb.org/tv/1399-game-of-thrones/season/1/episode/9"), setOf(nickels)),
        )
    }

    @Test
    fun `a TMDB reference in a video's own caption describes it`() {
        val captioned = TgMessage(chat, 40, video(nickels, "Nickels (2026) #movie_1313826"), "Nickels (2026) #movie_1313826")
        assertEquals(listOf(TgTmdbHint(nickels, "movie", 1313826)), ChannelHints.from(captioned, emptySet()))
    }

    @Test
    fun `nothing without a library video, a reference, or with two different titles`() {
        assertEquals(emptyList<TgTmdbHint>(), ChannelHints.from(note("#AgADunknown1 #movie_1"), setOf(nickels)))
        assertEquals(emptyList<TgTmdbHint>(), ChannelHints.from(note("⏳ Processing video… video_id: #$nickels"), setOf(nickels)))
        assertEquals(emptyList<TgTmdbHint>(), ChannelHints.from(note("#$nickels #movie_1 #movie_2"), setOf(nickels)))
    }

    // #245: a caption laid out as a card gives the title's details.

    private val hollywood = "AgAD1BIAAnLgWFM"
    private val posted = """
        Once Upon a Time in... Hollywood (2019)
        #movie_466272
        video_id: #$hollywood
        Year: 2019
        Genres: Comedy, Drama, Thriller
        Runtime: 162 min
        A faded television actor and his stunt double strive to achieve fame.
        https://www.themoviedb.org/movie/466272
    """.trimIndent()

    @Test
    fun `a card post gives the title, year, genres, runtime and summary`() {
        val card = TgCard(
            title = "Once Upon a Time in... Hollywood", year = 2019, genres = listOf("Comedy", "Drama", "Thriller"),
            runtimeMinutes = 162, overview = "A faded television actor and his stunt double strive to achieve fame.",
        )
        assertEquals(listOf(TgTmdbHint(hollywood, "movie", 466272, card = card)), ChannelHints.from(note(posted), setOf(hollywood)))
    }

    @Test
    fun `a headline without any Year, Genres or Runtime line is not a card`() {
        assertEquals(null, ChannelHints.card("Nickels (2026)\n#movie_1313826\nSome words"))
    }

    @Test
    fun `a first line that isn't Title (Year) is not a card`() {
        assertEquals(null, ChannelHints.card("✅ Video enrichment completed.\nYear: 2019\nGenres: Drama"))
        assertEquals(null, ChannelHints.card("#movie_1 (2019)\nYear: 2019"))
    }

    @Test
    fun `a Year line that disagrees with the headline means no card`() {
        assertEquals(null, ChannelHints.card("Heat (1995)\nYear: 2001\nGenres: Crime"))
    }

    @Test
    fun `unknown labels and links never end up in the summary`() {
        val card = ChannelHints.card("Heat (1995)\nDirector: Michael Mann\nRuntime: 2h 50m\nGenres: Crime, Drama\nhttps://x.y/z\nA heist.")
        assertEquals(TgCard("Heat", 1995, listOf("Crime", "Drama"), null, "A heist."), card)
    }

    @Test
    fun `a card without a TMDB reference sends nothing`() {
        assertEquals(emptyList<TgTmdbHint>(), ChannelHints.from(note("Heat (1995)\nvideo_id: #$hollywood\nYear: 1995"), setOf(hollywood)))
    }

    @Test
    fun `a photo post with the reference is the title's poster`() {
        val photo = TgMessage(chat, 77, null, posted, photo = true)
        assertEquals(listOf(77L), ChannelHints.from(photo, setOf(hollywood)).map { it.posterMessageId })
        assertEquals(listOf<Long?>(null), ChannelHints.from(note(posted), setOf(hollywood)).map { it.posterMessageId })
    }
}
