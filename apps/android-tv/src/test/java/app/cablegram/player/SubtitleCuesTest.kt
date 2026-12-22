package app.cablegram.player

import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleCuesTest {
    private val vtt = """WEBVTT

1
00:00:01.000 --> 00:00:03.500
<i>Hello</i> &amp; welcome

00:00:03,000 --> 00:00:05,000 line:90%
Second line
over two rows

01:00:00.000 --> 01:00:02.000
An hour in"""

    @Test
    fun `reads WebVTT and SRT times and drops tags`() {
        val cues = SubtitleCues.parse(vtt)
        assertEquals(listOf(1_000L, 3_000L, 3_600_000L), cues.map { it.startMs })
        assertEquals("Hello & welcome", cues[0].text)
        assertEquals("Second line\nover two rows", cues[1].text)
    }

    @Test
    fun `finds the text at a time and joins overlaps`() {
        val cues = SubtitleCues.parse(vtt.replace("\n", "\r\n"))
        assertEquals("", SubtitleCues.textAt(cues, 500))
        assertEquals("Hello & welcome", SubtitleCues.textAt(cues, 2_000))
        assertEquals("Hello & welcome\nSecond line\nover two rows", SubtitleCues.textAt(cues, 3_200))
        assertEquals("", SubtitleCues.textAt(cues, 5_000))
        assertEquals("An hour in", SubtitleCues.textAt(cues, 3_601_000))
    }

    @Test
    fun `skips blocks without a usable time`() {
        assertEquals(emptyList<SubtitleCue>(), SubtitleCues.parse("WEBVTT\n\nNOTE nothing here\n\nbad --> worse\ntext"))
    }
}
