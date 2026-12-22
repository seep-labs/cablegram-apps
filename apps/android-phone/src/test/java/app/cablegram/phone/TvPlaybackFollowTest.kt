package app.cablegram.phone

import org.junit.Assert.assertEquals
import org.junit.Test

class TvPlaybackFollowTest {
    private fun report(state: String, ageMs: Long? = 1_000, videoId: String? = "v1", originId: String? = null, online: Boolean = true) =
        TvPlayback(state, videoId, originId, positionMs = 0, ageMs = ageMs, online = online)

    private val longAgo = Long.MAX_VALUE

    @Test
    fun `a title that ended or was stopped on the TV clears the remote`() {
        assertEquals(TvFollow.Stopped, followTv(report("stopped", videoId = null), "v1", longAgo))
    }

    @Test
    fun `pause and play on the TV are followed`() {
        assertEquals(TvFollow.Playing(paused = true), followTv(report("paused"), "v1", longAgo))
        assertEquals(TvFollow.Playing(paused = false), followTv(report("playing"), "v1", longAgo))
    }

    @Test
    fun `the phone's id may be the TV's origin id`() {
        assertEquals(TvFollow.Playing(paused = true), followTv(report("paused", videoId = "server-1", originId = "v1"), "v1", longAgo))
    }

    @Test
    fun `a report made before the phone's own command is ignored`() {
        // The phone paused 2 s ago; the TV's "playing" is 3 s old.
        assertEquals(TvFollow.Keep, followTv(report("playing", ageMs = 3_000), "v1", sinceOwnCommandMs = 2_000))
        assertEquals(TvFollow.Playing(paused = true), followTv(report("paused", ageMs = 500), "v1", sinceOwnCommandMs = 2_000))
    }

    @Test
    fun `an older report wins once the command has settled`() {
        // Seen on device: the title ended on the TV 2 s before a Stop the TV then rejected. A stopped TV never
        // reports again, so the "stopped" must still win after the shield.
        val stopped = report("stopped", ageMs = 2_000 + OWN_COMMAND_SHIELD_MS, videoId = null)
        assertEquals(TvFollow.Keep, followTv(report("stopped", ageMs = 2_000, videoId = null), "v1", sinceOwnCommandMs = 0))
        assertEquals(TvFollow.Stopped, followTv(stopped, "v1", sinceOwnCommandMs = OWN_COMMAND_SHIELD_MS))
    }

    @Test
    fun `nothing reported yet keeps what the phone shows`() {
        assertEquals(TvFollow.Keep, followTv(report("unknown", ageMs = null), "v1", longAgo))
    }

    @Test
    fun `a TV that went away or stopped reporting is no longer playing`() {
        assertEquals(TvFollow.Stopped, followTv(report("playing", ageMs = TV_GONE_MS + 1, online = false), "v1", longAgo))
        assertEquals(TvFollow.Stopped, followTv(report("playing", ageMs = TV_PLAYING_STALE_MS + 1), "v1", longAgo))
        // A paused TV refreshes its report too, so an old pause means the player is gone (#249).
        assertEquals(TvFollow.Stopped, followTv(report("paused", ageMs = TV_PLAYING_STALE_MS + 1), "v1", longAgo))
        assertEquals(TvFollow.Playing(paused = true), followTv(report("paused", ageMs = TV_PLAYING_STALE_MS - 1), "v1", longAgo))
        // A short reconnect does not end playback on the phone.
        assertEquals(TvFollow.Playing(paused = false), followTv(report("playing", ageMs = 5_000, online = false), "v1", longAgo))
    }

    @Test
    fun `another title started on the TV is reported as such`() {
        assertEquals(TvFollow.Other("v2", "o2", paused = false), followTv(report("playing", videoId = "v2", originId = "o2"), "v1", longAgo))
    }

    @Test
    fun `playback started on the TV while phone is idle is discovered`() {
        assertEquals(TvFollow.Other("v1", "o1", paused = false), followTv(report("playing", videoId = "v1", originId = "o1"), null, longAgo))
        assertEquals(TvFollow.Other("v1", null, paused = true), followTv(report("paused", videoId = "v1", originId = null), null, longAgo))
    }

    @Test
    fun `catalog item id matches the TV's reported video id`() {
        assertEquals(
            TvFollow.Playing(paused = false),
            followTv(report("playing", videoId = "server-uuid", originId = null), "local-id", longAgo, nowPlayingCatalogId = "server-uuid"),
        )
    }

    @Test
    fun `matchPlayingItem resolves by local id, catalogItemId or originId`() {
        val local = LibraryItem(id = "local-1", catalogItemId = "cat-1", title = "Dune", filename = "dune.mkv", importedAt = "2026-01-01T00:00:00Z")
        val remote = LibraryItem(id = "cat-2", title = "Arrival", filename = "arrival.mkv", importedAt = "2026-01-01T00:00:00Z")
        val items = listOf(local, remote)
        assertEquals(local, matchPlayingItem(items, videoId = "cat-1", originId = null))
        assertEquals(local, matchPlayingItem(items, videoId = "unknown", originId = "local-1"))
        assertEquals(remote, matchPlayingItem(items, videoId = "cat-2", originId = "other-phone-id"))
        assertEquals(null, matchPlayingItem(items, videoId = "missing", originId = "missing"))
    }

    @Test
    fun `the remote points at the TV that is playing`() {
        assertEquals("b", tvToSelect("a", playingId = "b", online = mapOf("a" to true, "b" to true), manualChoice = false))
        assertEquals(null, tvToSelect("a", playingId = "a", online = mapOf("a" to true), manualChoice = false))
    }

    @Test
    fun `with nothing playing an offline selection gives way to an online TV`() {
        assertEquals("c", tvToSelect("a", playingId = null, online = mapOf("a" to false, "b" to false, "c" to true), manualChoice = false))
        assertEquals(null, tvToSelect("a", playingId = null, online = mapOf("a" to true, "b" to true), manualChoice = false))
        assertEquals(null, tvToSelect("a", playingId = null, online = mapOf("a" to false, "b" to false), manualChoice = false))
        // No report for the selected TV (an older server): keep it.
        assertEquals(null, tvToSelect("a", playingId = null, online = mapOf("b" to true), manualChoice = false))
    }

    @Test
    fun `a TV picked by hand is kept`() {
        assertEquals(null, tvToSelect("a", playingId = "b", online = mapOf("a" to false, "b" to true), manualChoice = true))
    }
}
