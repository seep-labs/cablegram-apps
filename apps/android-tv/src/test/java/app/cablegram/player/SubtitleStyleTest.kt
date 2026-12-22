package app.cablegram.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleStyleTest {
    @Test
    fun `reads the server's style with defaults for null missing or unknown values`() {
        assertEquals(SubtitleStyle.DEFAULT, SubtitleStyle.from(null))
        assertEquals(SubtitleStyle.DEFAULT, SubtitleStyle.from(JsonNull))
        val full = Json.parseToJsonElement("""{"size":"large","color":"yellow","background":"solid","edge":"shadow","bold":true}""")
        assertEquals(
            SubtitleStyle(SubtitleStyle.Size.LARGE, SubtitleStyle.TextColor.YELLOW, SubtitleStyle.Background.SOLID, SubtitleStyle.Edge.SHADOW, true),
            SubtitleStyle.from(full),
        )
        val odd = Json.parseToJsonElement("""{"size":"huge","color":"cyan","bold":"yes"}""")
        assertEquals(SubtitleStyle.DEFAULT.copy(color = SubtitleStyle.TextColor.CYAN), SubtitleStyle.from(odd))
    }

    @Test
    fun `round-trips through the server's JSON`() {
        val style = SubtitleStyle(SubtitleStyle.Size.X_LARGE, SubtitleStyle.TextColor.GREEN, SubtitleStyle.Background.NONE, SubtitleStyle.Edge.NONE, true)
        assertEquals(style, SubtitleStyle.from(style.toJson()))
        assertEquals(setOf("size", "color", "background", "edge", "bold"), style.toJson().keys)
    }

    @Test
    fun `steps each field both ways and wraps around`() {
        val s = SubtitleStyle.DEFAULT
        assertEquals(SubtitleStyle.Size.LARGE, s.step(SubtitleStyle.Field.SIZE, 1).size)
        assertEquals(SubtitleStyle.Size.SMALL, s.step(SubtitleStyle.Field.SIZE, -1).size)
        assertEquals(SubtitleStyle.Size.SMALL, s.copy(size = SubtitleStyle.Size.X_LARGE).step(SubtitleStyle.Field.SIZE, 1).size)
        assertEquals(SubtitleStyle.TextColor.GREEN, s.step(SubtitleStyle.Field.COLOR, -1).color)
        assertEquals(true, s.step(SubtitleStyle.Field.BOLD, -1).bold)
        assertEquals(s, s.step(SubtitleStyle.Field.EDGE, 1).step(SubtitleStyle.Field.EDGE, -1))
    }

    @Test
    fun `maps the style to LibVLC options`() {
        val options = SubtitleStyle(SubtitleStyle.Size.LARGE, SubtitleStyle.TextColor.YELLOW, SubtitleStyle.Background.SOLID, SubtitleStyle.Edge.SHADOW, true).vlcOptions()
        assertTrue("--freetype-rel-fontsize=13" in options)
        assertTrue("--freetype-color=${0xFFE94D}" in options)
        assertTrue("--freetype-bold" in options)
        assertTrue("--freetype-background-opacity=255" in options)
        assertTrue("--freetype-outline-thickness=0" in options)
        assertTrue("--freetype-shadow-opacity=200" in options)
    }

    @Test
    fun `settings rows step the subtitle look with left right and ok`() {
        val ctx = PlaybackHudContext(
            isPlaying = true, positionMs = 0, durationMs = 1_000, audioTracks = emptyList(), subtitleTracks = emptyList(),
            selectedAudioId = null, selectedSubtitleId = null,
        )
        val open = PlaybackHudState(controlsVisible = true, overlay = OverlayMenu.PLAYER_SETTINGS, settingsRow = SettingsRow.SUBTITLE_DELAY)
        val (down, _) = reducePlaybackHud(open, DpadKey.DOWN, 0, ctx)
        assertEquals(SettingsRow.SUBTITLE_SIZE, down.settingsRow)
        assertEquals(listOf(HudEffect.StepSubtitleStyle(SubtitleStyle.Field.SIZE, -1)), reducePlaybackHud(down, DpadKey.LEFT, 0, ctx).second)
        assertEquals(listOf(HudEffect.StepSubtitleStyle(SubtitleStyle.Field.SIZE, 1)), reducePlaybackHud(down, DpadKey.OK, 0, ctx).second)
        val last = open.copy(settingsRow = SettingsRow.SUBTITLE_BOLD)
        assertEquals(SettingsRow.SUBTITLE_BOLD, reducePlaybackHud(last, DpadKey.DOWN, 0, ctx).first.settingsRow)
        assertEquals(emptyList<HudEffect>(), reducePlaybackHud(open, DpadKey.OK, 0, ctx).second)
    }
}
