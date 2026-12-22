package app.cablegram.data

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelPosterCacheTest {
    private val dir: File = Files.createTempDirectory("posters").toFile()

    @Test
    fun `a photo is loaded once in the background, then answered from disk`() = runTest {
        val asked = mutableListOf<Long>()
        val loaded = mutableListOf<String>()
        val cache = ChannelPosterCache(dir, this, load = { asked += it; byteArrayOf(1, 2, 3) }, onLoaded = { id, _ -> loaded += id }, io = StandardTestDispatcher(testScheduler))
        assertNull(cache.posterUri("item-1", 42))
        advanceUntilIdle()
        assertEquals(listOf(42L), asked)
        assertEquals(listOf("item-1"), loaded)
        val uri = cache.posterUri("item-1", 42)
        assertTrue(uri!!.startsWith("file:"))
        assertEquals(listOf(42L), asked)
    }

    @Test
    fun `without Telegram it waits before asking again, and a newer post replaces the old photo`() = runTest {
        var clock = 0L
        var answer: ByteArray? = null
        var asks = 0
        val cache = ChannelPosterCache(dir, this, load = { asks++; answer }, onLoaded = { _, _ -> }, retryAfterMs = 1000, now = { clock }, io = StandardTestDispatcher(testScheduler))
        cache.posterUri("item-2", 1); advanceUntilIdle()
        cache.posterUri("item-2", 1); advanceUntilIdle()
        assertEquals(1, asks)
        clock = 1000; answer = byteArrayOf(9)
        cache.posterUri("item-2", 1); advanceUntilIdle()
        assertEquals(2, asks)
        cache.posterUri("item-2", 2); advanceUntilIdle()
        assertEquals(listOf("item-2-2.jpg"), dir.list()!!.filter { it.startsWith("item-2") })
    }
}
