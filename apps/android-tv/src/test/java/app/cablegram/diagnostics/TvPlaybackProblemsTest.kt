package app.cablegram.diagnostics

import app.cablegram.telegram.TgConnection
import io.sentry.SentryLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #252: a failed playback says how the film was reaching the TV, without URLs or ids. */
class TvPlaybackProblemsTest {
    private val problem = TvPlaybackProblem(
        transport = "relay",
        telegramViaPhone = true,
        message = "Your phone couldn't reach Telegram just now. Check that the phone is online, then try again.",
        recoveryTried = true,
        tvOnline = true,
        telegramConnection = null,
    )

    @Test
    fun `the event carries the transport and what was tried as tags`() {
        val event = TvPlaybackProblems.event(problem)
        assertEquals(SentryLevel.WARNING, event.level)
        assertEquals("relay", event.getTag("transport"))
        assertEquals("true", event.getTag("telegram_via_phone"))
        assertEquals("true", event.getTag("recovery_tried"))
        assertNull(event.getTag("tg_connection"))
        assertEquals("Ready", TvPlaybackProblems.event(problem.copy(transport = "telegram", telegramConnection = TgConnection.Ready)).getTag("tg_connection"))
    }

    @Test
    fun `the same failure is sent once per ten minutes`() {
        assertTrue(TvPlaybackProblems.shouldSend(problem, 5_000_000L))
        assertFalse(TvPlaybackProblems.shouldSend(problem, 5_000_000L + 60_000))
        assertTrue(TvPlaybackProblems.shouldSend(problem.copy(transport = "lan"), 5_000_000L + 60_000))
    }
}
