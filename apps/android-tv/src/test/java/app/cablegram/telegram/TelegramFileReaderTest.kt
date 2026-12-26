package app.cablegram.telegram

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Shared by apps/android-phone and apps/android-tv tests (spec 004). Keep both copies identical.

class TelegramFileReaderTest {
    private val mb = TelegramFileReader.MB

    @Test
    fun `range header parsing covers what players send`() {
        assertEquals(ByteRange.Full(1000), ByteRange.parse(null, 1000))
        assertEquals(ByteRange.Partial(0, 999, 1000), ByteRange.parse("bytes=0-", 1000))
        assertEquals(ByteRange.Partial(100, 199, 1000), ByteRange.parse("bytes=100-199", 1000))
        assertEquals(ByteRange.Partial(900, 999, 1000), ByteRange.parse("bytes=900-5000", 1000))
        assertEquals(ByteRange.Partial(900, 999, 1000), ByteRange.parse("bytes=-100", 1000))
        assertEquals(ByteRange.Unsatisfiable(1000), ByteRange.parse("bytes=1000-", 1000))
        assertEquals(ByteRange.Unsatisfiable(1000), ByteRange.parse("bytes=500-400", 1000))
        assertEquals(ByteRange.Full(1000), ByteRange.parse("items=0-1", 1000))
        assertEquals("bytes 100-199/1000", (ByteRange.parse("bytes=100-199", 1000) as ByteRange.Partial).contentRange)
    }

    @Test
    fun `reads wait for Telegram and never ask for more than a window`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 4096)
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, clock = { testScheduler.currentTime })

        val read = async { reader.read(1, position = 0, want = 512) }
        runCurrent()
        assertEquals(listOf("download:1@0+1024"), api.calls)
        api.deliver(1, bytes = 300)
        val bytes = read.await()!!
        assertEquals("only what is downloaded is served", 300, bytes.size)
        assertArrayEquals(api.content.getValue(1).copyOfRange(0, 300), bytes)
        assertEquals(300, reader.bytesServed.get())
    }

    @Test
    fun `the window moves with the reader`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 8192)
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, clock = { testScheduler.currentTime })
        assertFalse(reader.needsMove(0, 700))
        assertTrue("past window - refillAt", reader.needsMove(0, 800))
        assertTrue("seek backwards", reader.needsMove(1000, 10))
        assertTrue(reader.needsMove(null, 0))

        api.deliver(1, 1024)
        reader.read(1, 0, 100)
        api.files[1] = api.files.getValue(1).copy(downloadedPrefixSize = 8192) // everything present
        val next = async { reader.read(1, 900, 100) }
        runCurrent()
        api.deliver(1, 200)
        assertEquals(100, next.await()!!.size)
        assertEquals(listOf("download:1@0+1024", "download:1@900+1024"), api.calls)
    }

    @Test
    fun `after a seek the old stream stops and cannot pull the window back`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 8192)
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, clock = { testScheduler.currentTime })

        val before = reader.openStream(1)
        val old = async { reader.read(1, position = 0, want = 100, stream = before) }
        runCurrent()
        val seek = reader.openStream(1)
        val new = async { reader.read(1, position = 4096, want = 100, stream = seek) }
        runCurrent()
        testScheduler.advanceTimeBy(5_000)
        runCurrent()

        assertNull("the old stream ends well before the 60 second timeout", old.await())
        assertEquals(
            "the window went to the seek once and stayed there",
            listOf("download:1@0+1024", "download:1@4096+1024"),
            api.calls,
        )
        api.deliver(1, bytes = 300)
        assertEquals(100, new.await()!!.size)
        assertTrue(reader.isNewestStream(1, seek))
        assertFalse(reader.isNewestStream(1, before))
    }

    @Test
    fun `the local copy is dropped once it exceeds the storage cap`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 64 * 1024)
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, maxStored = 2048, clock = { testScheduler.currentTime })
        api.deliver(1, bytes = 1024, stored = 1024)
        reader.read(1, 0, 10)
        // A seek far ahead after 3 KB were stored: drop, then download at the new position.
        api.files[1] = api.files.getValue(1).copy(downloadedSize = 3072)
        val far = async { reader.read(1, 40_000, 10) }
        runCurrent()
        assertEquals(
            listOf("download:1@0+1024", "cancelDownload:1", "deleteLocalFile:1", "download:1@40000+1024"),
            api.calls,
        )
        api.deliver(1, bytes = 1024)
        assertEquals(10, far.await()!!.size)
    }

    @Test
    fun `dropping the local copy keeps what is ready ahead, so the player goes on`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 8192)
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, maxStored = 2048, keepAhead = 200, clock = { testScheduler.currentTime })
        api.deliver(1, bytes = 1024, stored = 1024)
        reader.read(1, 0, 10)
        api.files[1] = api.files.getValue(1).copy(downloadedSize = 3072)
        api.calls.clear()

        // Nothing is delivered after the drop: both reads come from memory.
        assertArrayEquals(api.content.getValue(1).copyOfRange(800, 950), reader.read(1, 800, 150))
        assertEquals(
            "the download goes on after the kept bytes",
            listOf("cancelDownload:1", "deleteLocalFile:1", "download:1@1000+1024"),
            api.calls,
        )
        assertArrayEquals(api.content.getValue(1).copyOfRange(950, 1000), reader.read(1, 950, 150))

        val next = async { reader.read(1, 1000, 100) }
        runCurrent()
        assertFalse(next.isCompleted)
        api.deliver(1, bytes = 300)
        assertArrayEquals(api.content.getValue(1).copyOfRange(1000, 1100), next.await())
        assertEquals("no second request", 3, api.calls.size)
    }

    @Test
    fun `a failed read is retried instead of ending the stream`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 4096)
        api.deliver(1, bytes = 4096)
        api.failReadsRemaining = 2
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, clock = { testScheduler.currentTime })
        assertEquals(64, reader.read(1, 0, 64)!!.size)
    }

    @Test
    fun `nothing arriving ends the read with null after the timeout`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 4096)
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, timeoutMs = 5_000, clock = { testScheduler.currentTime })
        assertNull(reader.read(1, 0, 64))
    }

    @Test
    fun `a stalled download is requested again and the read goes on`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 4096)
        val log = mutableListOf<String>()
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, log = log::add, clock = { testScheduler.currentTime })
        val first = async { reader.read(1, 0, 300) }
        runCurrent()
        api.deliver(1, bytes = 300)
        assertEquals(300, first.await()!!.size)

        // TDLib stops here and never says so.
        val next = async { reader.read(1, 300, 100) }
        testScheduler.advanceTimeBy(9_000)
        runCurrent()
        assertEquals("a short pause is not a stall", listOf("download:1@0+1024"), api.calls)
        testScheduler.advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf("download:1@0+1024", "cancelDownload:1", "download:1@300+1024"), api.calls)
        api.deliver(1, bytes = 200)
        assertEquals(100, next.await()!!.size)
        assertTrue(log.single().contains("stalled at 300"))
    }

    @Test
    fun `a slow download that still moves is left alone`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 4096)
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, clock = { testScheduler.currentTime })
        val read = async { reader.read(1, 0, 10) }
        runCurrent()
        read.cancel()
        val ahead = async { reader.read(1, 700, 10) }
        for (step in 1L..6L) {
            testScheduler.advanceTimeBy(8_000)
            api.deliver(1, bytes = step * 100)
            runCurrent()
        }
        assertEquals(listOf("download:1@0+1024"), api.calls)
        ahead.cancel()
    }

    @Test
    fun `a refused request is made again`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 4096)
        api.failDownloadsRemaining = 1
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, clock = { testScheduler.currentTime })
        val read = async { reader.read(1, 0, 10) }
        testScheduler.advanceTimeBy(3_000)
        runCurrent()
        assertEquals(listOf("download:1@0+1024", "download:1@0+1024"), api.calls)
        api.deliver(1, bytes = 100)
        assertEquals(10, read.await()!!.size)
    }

    @Test
    fun `stored bytes that cannot be read are dropped and fetched again`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 4096)
        val log = mutableListOf<String>()
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, log = log::add, clock = { testScheduler.currentTime })
        api.deliver(1, bytes = 500)
        api.failReadsRemaining = Int.MAX_VALUE
        val read = async { reader.read(1, 0, 10) }
        testScheduler.advanceTimeBy(11_000)
        runCurrent()
        assertEquals(listOf("download:1@0+1024", "cancelDownload:1", "deleteLocalFile:1", "download:1@0+1024"), api.calls)
        assertTrue(log.single().contains("error 400"))
        assertFalse("TDLib's own text can name the film", log.single().contains("Failed to read"))
        api.failReadsRemaining = 0
        api.deliver(1, bytes = 500)
        assertEquals(10, read.await()!!.size)
    }

    @Test
    fun `an abandoned read does not take the window from the newest one`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 8192)
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, clock = { testScheduler.currentTime })
        val abandoned = async { reader.read(1, 700, 10) }
        runCurrent()
        val newest = async { reader.read(1, 750, 10) }
        testScheduler.advanceTimeBy(11_000)
        runCurrent()
        assertEquals(listOf("download:1@700+1024", "cancelDownload:1", "download:1@750+1024"), api.calls.take(3))
        api.deliver(1, bytes = 100)
        assertEquals(10, newest.await()!!.size)
        abandoned.cancel()
    }

    @Test
    fun `a read that outlives a release still recovers from a stall`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(1, size = 4096)
        val reader = TelegramFileReader(api, window = 1024, refillAt = 256, clock = { testScheduler.currentTime })
        val read = async { reader.read(1, 0, 10) }
        runCurrent()
        reader.release(1) // the TV's previous connection closed
        api.calls.clear()
        testScheduler.advanceTimeBy(12_000)
        runCurrent()
        assertEquals(listOf("download:1@0+1024", "cancelDownload:1", "download:1@0+1024"), api.calls)
        api.deliver(1, bytes = 100)
        assertEquals(10, read.await()!!.size)
    }

    @Test
    fun `release cancels and deletes the local copy`() = runTest {
        val api = FakeTelegramApi()
        api.addFile(7, size = 10)
        TelegramFileReader(api).release(7)
        assertEquals(listOf("cancelDownload:7", "deleteLocalFile:7"), api.calls)
    }

    @Test
    fun `available bytes only count the contiguous prefix of the window`() {
        val f = TgFile(1, 10 * mb, "u", downloadOffset = 2 * mb, downloadedPrefixSize = mb, downloadedSize = 5 * mb, completed = false)
        assertEquals(0, TelegramFileReader.availableAt(f, 0))
        assertEquals(mb, TelegramFileReader.availableAt(f, 2 * mb))
        assertEquals(1, TelegramFileReader.availableAt(f, 3 * mb - 1))
        assertEquals(0, TelegramFileReader.availableAt(f, 3 * mb))
    }
}
