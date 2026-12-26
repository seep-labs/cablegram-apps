package app.cablegram

import app.cablegram.data.Video

/**
 * The library with [videoId]'s resume point moved to where the player stopped (#254). Closing the player shows the
 * cached library and the next sync runs up to 5 s later, so without this Continue Watching showed the old "… left"
 * until then. A title played to 95 % or more leaves Continue Watching, as the server
 * does for a completed title.
 */
internal fun List<Video>.withStoppedAt(videoId: String, positionSeconds: Int, durationSeconds: Int?, nowMs: Long = System.currentTimeMillis()): List<Video> {
    val finished = durationSeconds != null && durationSeconds > 0 && positionSeconds >= durationSeconds * 95 / 100
    val resume = if (finished || positionSeconds <= 0) null else positionSeconds
    return map { if (it.id == videoId) it.copy(resumePositionSeconds = resume, finished = finished, watchedAtMs = nowMs) else it }
}
