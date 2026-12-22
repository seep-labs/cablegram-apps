package app.cablegram.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.cablegram.telegram.TgConnection
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.protocol.Message
import java.util.concurrent.ConcurrentHashMap

/** A playback that ended in the Retry panel (#252), without URLs, ids or titles. */
data class TvPlaybackProblem(
    /** How the film was reaching the TV: lan, relay, cloud, telegram (this TV's own session) or telegram_via_phone. */
    val transport: String,
    /** Played through the phone's Telegram session, over the LAN or the relay. */
    val telegramViaPhone: Boolean,
    /** What the viewer was told; fixed texts from PlayerScreen, never user data. */
    val message: String,
    /** The other path was tried, or the one playing was re-opened, before giving up. */
    val recoveryTried: Boolean,
    val tvOnline: Boolean,
    /** This TV's TDLib connection, for Telegram played on the TV itself. */
    val telegramConnection: TgConnection?,
)

/**
 * Sends failed playbacks to Sentry as warnings, next to the phone's Telegram stream reports, so we can see whether
 * Telegram, the phone, the TV or Cablegram caused them (#252). Only when crash reporting is on; at most one event per
 * transport and message every [QUIET_MS].
 */
object TvPlaybackProblems {
    private val lastSent = ConcurrentHashMap<String, Long>()

    fun report(context: Context, problem: (tvOnline: Boolean) -> TvPlaybackProblem) {
        if (!Sentry.isEnabled()) return
        runCatching {
            val built = problem(tvOnline(context))
            if (!shouldSend(built, System.currentTimeMillis())) return
            Sentry.captureEvent(event(built))
        }.onFailure { android.util.Log.w("TvPlaybackProblems", "Couldn't report a playback problem", it) }
    }

    internal fun shouldSend(problem: TvPlaybackProblem, now: Long): Boolean {
        val key = "${problem.transport}|${problem.message}"
        val previous = lastSent[key]
        if (previous != null && now - previous < QUIET_MS) return false
        lastSent[key] = now
        return true
    }

    internal fun event(problem: TvPlaybackProblem): SentryEvent = SentryEvent().apply {
        level = SentryLevel.WARNING
        message = Message().apply { formatted = "TV playback failed (${problem.transport}): ${problem.message}" }
        fingerprints = listOf("tv-playback-failed", problem.transport, problem.message)
        setTag("area", "tv_playback")
        setTag("transport", problem.transport)
        setTag("telegram_via_phone", problem.telegramViaPhone.toString())
        setTag("recovery_tried", problem.recoveryTried.toString())
        setTag("tv_online", problem.tvOnline.toString())
        problem.telegramConnection?.let { setTag("tg_connection", it.name) }
        setExtra("message", problem.message)
    }

    private fun tvOnline(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private const val QUIET_MS = 10 * 60_000L
}
