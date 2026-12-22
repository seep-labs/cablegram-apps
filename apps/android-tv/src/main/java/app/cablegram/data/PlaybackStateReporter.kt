package app.cablegram.data

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

data class PlaybackReport(
    val state: String,
    val videoId: String?,
    val originId: String?,
    val positionMs: Long?,
    val seq: Long,
    val volume: Int? = null,
    /** The subtitle on screen; null when the player has not said yet. */
    val subtitle: ReportedSubtitle? = null,
    val subtitleTracks: List<ReportedSubtitle>? = null,
)

/**
 * CAB-57: tells the server what the player is doing, so the phone's remote follows a title that ends, stops or is
 * paused on the TV instead of showing the last command it sent. A change is sent at once; while a state lasts, the
 * position is refreshed every [refreshMs]. Reports go out one at a time and only the newest waiting one is sent.
 */
class PlaybackStateReporter(
    scope: CoroutineScope,
    private val send: suspend (PlaybackReport) -> Unit,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val refreshMs: Long = REFRESH_MS,
    // Starts at the wall clock, so a TV that restarted still reports above what the server kept from before.
    private var seq: Long = System.currentTimeMillis(),
) {
    private var last: PlaybackReport? = null
    private var subtitle: ReportedSubtitle? = null
    private var subtitleTracks: List<ReportedSubtitle>? = null
    private var lastQueuedAt = 0L
    private val pending = Channel<PlaybackReport>(Channel.CONFLATED)

    init {
        scope.launch { for (report in pending) runCatching { send(report) } }
    }

    fun playing(videoId: String, originId: String?, positionMs: Long, volume: Int? = null) = report("playing", videoId, originId, positionMs, volume)
    fun paused(videoId: String, originId: String?, positionMs: Long, volume: Int? = null) = report("paused", videoId, originId, positionMs, volume)
    fun stopped() {
        subtitle = null; subtitleTracks = null
        report("stopped", null, null, null)
    }

    /** The subtitle on screen and the ones to switch to. A change is sent at once, so the phone's Subtitles screen follows. */
    fun subtitles(current: ReportedSubtitle?, tracks: List<ReportedSubtitle>?) {
        if (current == subtitle && tracks == subtitleTracks) return
        subtitle = current; subtitleTracks = tracks
        val previous = last ?: return
        if (previous.state == "stopped") return
        val next = previous.copy(seq = ++seq, subtitle = current, subtitleTracks = tracks)
        last = next
        lastQueuedAt = nowMs()
        pending.trySend(next)
    }

    /**
     * Sends the last report again (with a new sequence) once [refreshMs] has passed, so the server's copy stays fresh
     * while a title sits paused: the phone treats an old playing or paused report as a player that is gone (#249).
     */
    fun refresh() {
        val previous = last ?: return
        if (previous.state == "stopped" || nowMs() - lastQueuedAt < refreshMs) return
        val next = previous.copy(seq = ++seq)
        last = next
        lastQueuedAt = nowMs()
        pending.trySend(next)
    }

    private fun report(state: String, videoId: String?, originId: String?, positionMs: Long?, volume: Int? = null) {
        val previous = last
        val changed = previous == null || previous.state != state || previous.videoId != videoId
        if (!changed && (state == "stopped" || nowMs() - lastQueuedAt < refreshMs)) return
        val next = PlaybackReport(state, videoId, originId, positionMs, ++seq, volume, subtitle.takeIf { state != "stopped" }, subtitleTracks.takeIf { state != "stopped" })
        last = next
        lastQueuedAt = nowMs()
        pending.trySend(next)
    }

    companion object {
        const val REFRESH_MS = 15_000L
    }
}
