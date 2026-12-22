package app.cablegram.phone

/** What a TV last said its player was doing (`GET /api/control/playback/{deviceId}`). */
data class TvPlayback(
    val state: String,
    val videoId: String?,
    val originId: String?,
    val positionMs: Long?,
    /** How long ago the server received the report; null when the TV has not reported since the server started. */
    val ageMs: Long?,
    val online: Boolean,
    val volume: Int? = null,
    /** The subtitle on screen there; null from a TV that does not report it. */
    val subtitle: TvSubtitle? = null,
    /** The subtitles it can switch to; null when it takes no track choice from the phone (LG, Samsung). */
    val subtitleTracks: List<TvSubtitle>? = null,
)

/**
 * A subtitle as the TV reports it: [kind] "cablegram" (a saved subtitle), "embedded" (a track inside the video file,
 * [key] naming its saved timing fix) or "off". [text] is false for picture subtitles, whose look cannot change.
 */
data class TvSubtitle(
    val kind: String,
    val id: String? = null,
    val key: String? = null,
    val language: String? = null,
    val label: String? = null,
    val text: Boolean = true,
    val delayMs: Long? = null,
)

/** What the phone's remote should do after reading [TvPlayback]. */
sealed interface TvFollow {
    /** Nothing new, or nothing the phone can trust: keep showing what it has. */
    data object Keep : TvFollow
    /** The TV is not playing anything (the title ended or was stopped there, or the TV went away). */
    data object Stopped : TvFollow
    data class Playing(val paused: Boolean) : TvFollow
    /** The TV is playing another title, started on the TV itself. */
    data class Other(val videoId: String?, val originId: String?, val paused: Boolean) : TvFollow
}

/** How often the phone asks while a title plays on a TV and the app is open. */
const val TV_FOLLOW_POLL_MS = 3_000L
/** How often the phone checks an idle paired TV while the app is open, so TV-started playback appears on the phone. */
const val TV_IDLE_FOLLOW_POLL_MS = 6_000L
/** For this long after the phone's own command, a TV report made before it is not trusted (CAB-57). */
const val OWN_COMMAND_SHIELD_MS = 10_000L
/**
 * A TV with a title open refreshes its report every 15 s, paused or playing; one this old means the player is gone
 * (closed with Home, the screensaver, sleep or a crash) without a "stopped" report (#249).
 */
const val TV_PLAYING_STALE_MS = 45_000L
/** A TV's answers to play, pause or stop that mean it has no player open, so nothing plays there (#249). */
val NOTHING_PLAYING_REASONS = setOf("not_applicable", "not_handled", "player_closed")

/** The TV's command channel has been closed this long: it is off or the app was closed. */
const val TV_GONE_MS = 20_000L

/**
 * CAB-57: the phone's remote follows the TV instead of the last command it sent. [sinceOwnCommandMs] is how long ago
 * this phone's last command was answered: shortly after it, a report older than that may predate the command's effect.
 * Later the TV's newest report wins. A stopped TV does not report again; a playing or paused one refreshes its report.
 */
fun followTv(
    report: TvPlayback,
    nowPlayingId: String?,
    sinceOwnCommandMs: Long,
    nowPlayingCatalogId: String? = null,
): TvFollow {
    val age = report.ageMs ?: return TvFollow.Keep
    if (report.state == "unknown") return TvFollow.Keep
    if (age >= sinceOwnCommandMs && sinceOwnCommandMs < OWN_COMMAND_SHIELD_MS) return TvFollow.Keep
    if (!report.online && age > TV_GONE_MS) return TvFollow.Stopped
    return when (report.state) {
        "stopped" -> TvFollow.Stopped
        "playing", "paused" -> {
            val paused = report.state == "paused"
            val sameTitle = nowPlayingId != null && (
                nowPlayingId == report.videoId ||
                    nowPlayingId == report.originId ||
                    (nowPlayingCatalogId != null && nowPlayingCatalogId == report.videoId)
                )
            if (age > TV_PLAYING_STALE_MS) TvFollow.Stopped
            else if (sameTitle) TvFollow.Playing(paused)
            else if (report.videoId != null || report.originId != null) TvFollow.Other(report.videoId, report.originId, paused)
            else TvFollow.Playing(paused)
        }
        else -> TvFollow.Keep
    }
}

/** Matches a TV playback report (`videoId` catalog UUID and/or `originId` local identity) to a phone library item. */
fun matchPlayingItem(items: List<LibraryItem>, videoId: String?, originId: String?): LibraryItem? {
    if (videoId.isNullOrBlank() && originId.isNullOrBlank()) return null
    return items.firstOrNull { item ->
        (videoId != null && (item.id == videoId || item.catalogItemId == videoId)) ||
            (originId != null && (item.id == originId || item.catalogItemId == originId))
    }
}

/**
 * Which paired TV the remote should point at after a round of playback reports, or null to keep [selectedId].
 * A TV that is playing wins; with nothing playing, an offline selection gives way to the first online TV in
 * [online] (in poll order). A TV the person picked by hand ([manualChoice]) is never overridden.
 */
fun tvToSelect(selectedId: String?, playingId: String?, online: Map<String, Boolean>, manualChoice: Boolean): String? {
    if (manualChoice) return null
    if (playingId != null) return playingId.takeIf { it != selectedId }
    if (selectedId != null && online[selectedId] != false) return null
    return online.entries.firstOrNull { it.value && it.key != selectedId }?.key
}
