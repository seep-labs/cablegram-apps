package app.cablegram.phone

import app.cablegram.telegram.TelegramSession
import app.cablegram.telegram.TelegramState
import app.cablegram.telegram.TgUser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Runs the step after Telegram sign-in (library channel, household link), one at a time and always for the session
 * that is signing in. A job still waiting on a replaced session never signs in, so it must not block the new one:
 * the sheet would then show "Setting up your channel…" forever with nothing running.
 *
 * Call from the main thread.
 */
internal class TelegramFinisher(
    private val scope: CoroutineScope,
    private val finish: suspend (TelegramSession, TgUser) -> Unit,
) {
    private var job: Job? = null
    private var session: TelegramSession? = null

    /** Finishes [session] once it is ready; does nothing if that is already under way for this same session. */
    fun ensure(session: TelegramSession) {
        if (job?.isActive == true && this.session === session) return
        replace(session) {
            val ready = session.state.first { it is TelegramState.Ready } as TelegramState.Ready
            finish(session, ready.user)
        }
    }

    /** Stops the running job, waits until it has cleaned up, then runs [block] for [session]. */
    fun replace(session: TelegramSession, block: suspend CoroutineScope.() -> Unit) {
        val previous = job
        this.session = session
        job = scope.launch {
            previous?.cancelAndJoin()
            block()
        }
    }
}

/** Telegram is signed in, but the household link isn't there yet, nothing is making it and no error is shown. */
internal fun telegramSetupPending(state: TelegramState, linked: Boolean, finishing: Boolean, message: String?): Boolean =
    state is TelegramState.Ready && !linked && !finishing && message == null
