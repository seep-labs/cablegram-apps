package app.cablegram.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MetadataCreditTest {
    @Test
    fun `the artwork's address names the service to credit`() {
        assertEquals(MetadataCredit.TheTvdb, MetadataCredit.of("https://artworks.thetvdb.com/banners/v4/movie/1/posters/a.jpg"))
        assertEquals(MetadataCredit.Tmdb, MetadataCredit.of("https://image.tmdb.org/t/p/w500/a.jpg"))
        assertEquals(MetadataCredit.TheTvdb, MetadataCredit.of(null, "https://artworks.thetvdb.com/backgrounds/a.jpg"))
    }

    @Test
    fun `the server's copy of the artwork credits the same service`() {
        assertEquals(MetadataCredit.TheTvdb, MetadataCredit.of("https://api.cablegram.app/api/artwork/tvdb/abc/banners/a.jpg"))
        assertEquals(MetadataCredit.Tmdb, MetadataCredit.of("https://api.cablegram.app/api/artwork/tmdb/abc/t/p/w500/a.jpg"))
        assertNull(MetadataCredit.of("https://example.com/x/api/artwork/tvdb/a.jpg"))
    }

    @Test
    fun `the user's own cover, no cover and look-alike addresses credit nobody`() {
        assertNull(MetadataCredit.of(null))
        assertNull(MetadataCredit.of("https://api.cablegram.app/api/catalog/items/1/poster"))
        assertNull(MetadataCredit.of("https://example.com/artworks.thetvdb.com/a.jpg"))
        assertNull(MetadataCredit.of("not a url"))
    }
}
