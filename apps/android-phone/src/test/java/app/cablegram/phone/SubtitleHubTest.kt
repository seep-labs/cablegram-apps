package app.cablegram.phone

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubtitleHubTest {
    private val saved = SavedSubtitleTiming(id = "s1", language = "en", offset = 1.5, scale = 1.001, cues = emptyList())

    @Test
    fun `timing follows the track the TV shows, else the saved subtitle`() {
        val embedded = TvSubtitle("embedded", id = "3", key = "en:1")
        assertEquals(TimingTarget.Embedded("en:1"), timingTarget(playingHere = true, tvSubtitle = embedded, saved = saved))
        assertEquals(TimingTarget.Saved("s1", 1.001), timingTarget(true, TvSubtitle("cablegram", id = "1000"), saved))
        // An older TV reports nothing: the saved subtitle, as before.
        assertEquals(TimingTarget.Saved("s1", 1.001), timingTarget(true, null, saved))
        assertNull(timingTarget(true, TvSubtitle("off"), saved))
        // A track inside the file can only be lined up while it plays on the TV.
        assertEquals(TimingTarget.Saved("s1", 1.001), timingTarget(false, embedded, saved))
        assertNull(timingTarget(false, null, null))
        assertNull(timingTarget(true, embedded.copy(key = null), saved))
    }

    @Test
    fun `a step stays within ten minutes either way`() {
        assertEquals(1_250L, nextTimingMs(1_000L, 250L))
        assertEquals(600_000L, nextTimingMs(599_900L, 1_000L))
        assertEquals(-600_000L, nextTimingMs(-599_900L, -1_000L))
    }

    @Test
    fun `the TV's subtitle report is read, and an unknown kind is ignored`() {
        val o = Json.parseToJsonElement("""{"kind":"embedded","id":"4","key":"fa:1","language":"fa","label":"Persian","text":false,"delay_ms":-500}""") as JsonObject
        assertEquals(TvSubtitle("embedded", "4", "fa:1", "fa", "Persian", text = false, delayMs = -500), tvSubtitle(o))
        assertNull(tvSubtitle(Json.parseToJsonElement("""{"kind":"teletext"}""") as JsonObject))
        assertEquals(TvSubtitle("off"), tvSubtitle(Json.parseToJsonElement("""{"kind":"off"}""") as JsonObject))
    }
}
