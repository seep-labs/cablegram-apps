package app.cablegram.phone

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** #245: a library channel post's photo is the title's poster. */
@RunWith(RobolectricTestRunner::class)
class LibraryStoreChannelPosterTest {
    private lateinit var store: LibraryStore

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        LibraryStore::class.java.getDeclaredField("instance").apply { isAccessible = true; set(null, null) }
        java.io.File(context.filesDir, "library").deleteRecursively()
        store = LibraryStore(context)
    }

    private fun register(posterMessage: Long?) = store.registerTelegram(
        RemoteCatalogItem(id = "film", title = "Film", channelPoster = posterMessage?.let { ChannelPoster(it) }),
        RemoteCatalogSource(kind = "telegram", stableSourceKey = "tgfile:abc"),
    )

    @Test fun `the post's photo becomes the poster and a later catalog poster doesn't replace it`() {
        register(77)
        assertEquals(77L, store.get("film")!!.channelPosterMessageId)
        store.writeChannelPoster("film", 77, byteArrayOf(1))
        val shown = store.get("film")!!
        assertEquals(ARTWORK_CHANNEL, shown.artworkOrigin)
        assertEquals(77L, shown.channelPosterShown)
        assertFalse(canSaveArtworkToHousehold(shown))

        assertNull(store.writeCatalogPoster("film", byteArrayOf(2)))
        assertArrayEquals(byteArrayOf(1), store.posterFile(store.get("film")!!)!!.readBytes())

        // The reference no longer names a photo post: the catalog poster may come back.
        register(null)
        store.writeCatalogPoster("film", byteArrayOf(2))
        assertEquals(ARTWORK_CATALOG, store.get("film")!!.artworkOrigin)
    }

    @Test fun `a cover chosen by hand stays`() {
        register(77)
        store.updateItem("film") { it.copy(artworkUserSelected = true, artworkOrigin = "frame") }
        assertNull(store.writeChannelPoster("film", 77, byteArrayOf(1)))
        assertEquals("frame", store.get("film")!!.artworkOrigin)
    }
}
