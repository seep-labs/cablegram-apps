package app.cablegram.data

import app.cablegram.player.fourccName
import app.cablegram.player.isPictureSubtitleCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbeddedSubtitleKeysTest {
    @Test
    fun `languages come down to two-letter codes however the file names them`() {
        assertEquals("en", EmbeddedSubtitleKeys.language("eng"))
        assertEquals("en", EmbeddedSubtitleKeys.language("English"))
        assertEquals("en", EmbeddedSubtitleKeys.language("en-US"))
        assertEquals("fa", EmbeddedSubtitleKeys.language("per"))
        assertEquals("fa", EmbeddedSubtitleKeys.language("fas"))
        assertEquals("de", EmbeddedSubtitleKeys.language("ger"))
        assertEquals("und", EmbeddedSubtitleKeys.language(null))
        assertEquals("und", EmbeddedSubtitleKeys.language("Track 3"))
    }

    @Test
    fun `each track is keyed by its language and its place among that language's tracks`() {
        assertEquals(listOf("en:1", "fa:1", "en:2", "und:1"), EmbeddedSubtitleKeys.keys(listOf("eng", "per", "en", null)))
    }

    @Test
    fun `picture subtitles are told apart from text by their codec`() {
        assertTrue(isPictureSubtitleCodec("pgs "))
        assertTrue(isPictureSubtitleCodec("spu "))
        assertFalse(isPictureSubtitleCodec("subt"))
        assertFalse(isPictureSubtitleCodec("ssa "))
        // VLC names PGS (Blu-ray) subtitles VLC_FOURCC('b','d','p','g'); the emulator run reported them as text before.
        val pgs = fourccName('b'.code or ('d'.code shl 8) or ('p'.code shl 16) or ('g'.code shl 24))
        assertEquals("bdpg", pgs)
        assertTrue(isPictureSubtitleCodec(pgs))
        assertTrue(isPictureSubtitleCodec("hdmv_pgs_subtitle"))
    }
}
