package app.cablegram.phone.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.cablegram.phone.PhoneApplication
import app.cablegram.telegram.TgConnection
import app.cablegram.telegram.TgException
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.protocol.Message
import java.util.concurrent.ConcurrentHashMap

/** Where streaming a Telegram title to a TV went wrong on the phone (#252). */
enum class StreamProblemStage(val tag: String) {
    /** The household's hidden/deleted titles could not be loaded from Cablegram's server. */
    RemovedList("removed_list"),
    /** Cablegram's server did not give the library channel. */
    ChannelId("channel_id"),
    /** Telegram on the phone was still starting when the TV's request gave up waiting. */
    SessionStart("session_start"),
    /** Reading the library channel's video list from Telegram failed. */
    ChannelRead("channel_read"),
    /** Telegram delivered no bytes of the film in time. */
    FileRead("file_read"),
}

/** Whose side the problem was on: what #252 asks to tell apart. */
enum class ProblemOrigin(val tag: String) { Device("device"), Telegram("telegram"), CablegramServer("cablegram_server"), Unknown("unknown") }

data class TelegramStreamProblem(
    val stage: StreamProblemStage,
    /** TDLib's connection to Telegram when it happened. */
    val connection: TgConnection,
    /** The phone had a validated internet connection. */
    val deviceOnline: Boolean,
    val error: Throwable? = null,
) {
    val telegramErrorCode: Int? get() = (error as? TgException ?: error?.cause as? TgException)?.code
    val telegramErrorName: String? get() = (error as? TgException ?: error?.cause as? TgException)?.name

    /**
     * No internet on the phone is the device. TDLib waiting for a network is the device too; TDLib online but still
     * connecting means Telegram's servers can't be reached from this network (an outage, or a network that blocks them).
     * Cablegram's server steps fail on our side when the phone itself is online.
     */
    val origin: ProblemOrigin get() = when {
        !deviceOnline || connection == TgConnection.WaitingForNetwork -> ProblemOrigin.Device
        stage == StreamProblemStage.RemovedList || stage == StreamProblemStage.ChannelId -> ProblemOrigin.CablegramServer
        connection == TgConnection.Connecting || connection == TgConnection.ConnectingToProxy -> ProblemOrigin.Telegram
        telegramErrorCode != null -> ProblemOrigin.Telegram
        // Connected to Telegram, yet no bytes in time: Telegram's file servers were slow.
        stage == StreamProblemStage.FileRead && connection == TgConnection.Ready -> ProblemOrigin.Telegram
        else -> ProblemOrigin.Unknown
    }
}

/**
 * Sends Telegram streaming problems to Sentry as warnings, so we can see whether Telegram, the device or Cablegram's
 * server caused them (#252). Only when the user turned crash reporting on (Sentry is then running); never with file,
 * chat or account ids. At most one event per stage and origin every [QUIET_MS], so a stalling film can't flood it.
 */
object TelegramStreamProblems {
    private val lastSent = ConcurrentHashMap<String, Long>()

    fun report(context: Context, stage: StreamProblemStage, connection: TgConnection, error: Throwable? = null) {
        if (!Sentry.isEnabled()) return
        runCatching {
            val problem = TelegramStreamProblem(stage, connection, deviceOnline(context), error)
            if (!shouldSend(problem, System.currentTimeMillis())) return
            Sentry.captureEvent(event(problem, appForeground(context), networkType(context)))
        }.onFailure { android.util.Log.w("TelegramStreamProblems", "Couldn't report a Telegram stream problem", it) }
    }

    internal fun shouldSend(problem: TelegramStreamProblem, now: Long): Boolean {
        val key = "${problem.stage.tag}|${problem.origin.tag}"
        val previous = lastSent[key]
        if (previous != null && now - previous < QUIET_MS) return false
        lastSent[key] = now
        return true
    }

    internal fun event(problem: TelegramStreamProblem, appForeground: Boolean?, network: String): SentryEvent = SentryEvent().apply {
        level = SentryLevel.WARNING
        message = Message().apply { formatted = "Telegram stream to TV: ${problem.stage.tag} failed (${problem.origin.tag})" }
        // One issue per stage and origin in Sentry, however the details vary.
        fingerprints = listOf("telegram-stream", problem.stage.tag, problem.origin.tag)
        setTag("area", "telegram_stream")
        setTag("stage", problem.stage.tag)
        setTag("origin", problem.origin.tag)
        setTag("tg_connection", problem.connection.name)
        setTag("device_online", problem.deviceOnline.toString())
        setTag("network", network)
        appForeground?.let { setTag("app_foreground", it.toString()) }
        problem.telegramErrorCode?.let { setTag("tg_error_code", it.toString()) }
        problem.telegramErrorName?.let { setTag("tg_error", it) }
        problem.error?.let { setExtra("error", "${it.javaClass.simpleName}: ${it.message.orEmpty()}") }
    }

    private fun deviceOnline(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun networkType(context: Context): String = app.cablegram.phone.RelayConsent.networkType(context)

    private fun appForeground(context: Context): Boolean? = (context.applicationContext as? PhoneApplication)?.foreground?.value

    private const val QUIET_MS = 10 * 60_000L
}
