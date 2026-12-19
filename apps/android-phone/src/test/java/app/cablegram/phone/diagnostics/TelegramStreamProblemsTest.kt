package app.cablegram.phone.diagnostics

import app.cablegram.phone.TelegramLookupUnavailable
import app.cablegram.telegram.TgConnection
import app.cablegram.telegram.TgException
import io.sentry.SentryLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #252: a failed Telegram stream says whose side it was on: the device, Telegram or Cablegram's server. */
class TelegramStreamProblemsTest {
    private fun origin(stage: StreamProblemStage, connection: TgConnection, online: Boolean = true, error: Throwable? = null) =
        TelegramStreamProblem(stage, connection, online, error).origin

    @Test
    fun `no internet on the phone is the device, whatever failed`() {
        assertEquals(ProblemOrigin.Device, origin(StreamProblemStage.ChannelId, TgConnection.Ready, online = false))
        assertEquals(ProblemOrigin.Device, origin(StreamProblemStage.FileRead, TgConnection.WaitingForNetwork))
    }

    @Test
    fun `Cablegram's server steps are ours when the phone is online`() {
        assertEquals(ProblemOrigin.CablegramServer, origin(StreamProblemStage.RemovedList, TgConnection.Ready))
        assertEquals(ProblemOrigin.CablegramServer, origin(StreamProblemStage.ChannelId, TgConnection.Connecting))
    }

    @Test
    fun `Telegram unreachable, a Telegram error and slow delivery are Telegram`() {
        assertEquals(ProblemOrigin.Telegram, origin(StreamProblemStage.FileRead, TgConnection.Connecting))
        assertEquals(ProblemOrigin.Telegram, origin(StreamProblemStage.SessionStart, TgConnection.ConnectingToProxy))
        val wrapped = TelegramLookupUnavailable("library channel unreadable", TgException(500, "INTERNAL"))
        assertEquals(ProblemOrigin.Telegram, origin(StreamProblemStage.ChannelRead, TgConnection.Ready, error = wrapped.cause))
        assertEquals(ProblemOrigin.Telegram, origin(StreamProblemStage.FileRead, TgConnection.Ready))
    }

    @Test
    fun `a session that didn't start with no other sign is unknown`() {
        assertEquals(ProblemOrigin.Unknown, origin(StreamProblemStage.SessionStart, TgConnection.Unknown))
    }

    @Test
    fun `the event carries the stage, origin and states as tags, and no ids`() {
        val problem = TelegramStreamProblem(StreamProblemStage.ChannelRead, TgConnection.Ready, true, TgException(420, "FLOOD_WAIT_30"))
        val event = TelegramStreamProblems.event(problem, appForeground = false, network = "wifi")
        assertEquals(SentryLevel.WARNING, event.level)
        assertEquals("channel_read", event.getTag("stage"))
        assertEquals("telegram", event.getTag("origin"))
        assertEquals("Ready", event.getTag("tg_connection"))
        assertEquals("false", event.getTag("app_foreground"))
        assertEquals("420", event.getTag("tg_error_code"))
        assertEquals("FLOOD_WAIT_30", event.getTag("tg_error"))
        assertEquals(listOf("telegram-stream", "channel_read", "telegram"), event.fingerprints)
        assertNull(event.getTag("file"))
    }

    @Test
    fun `the same stage and origin is sent once per ten minutes`() {
        val problem = TelegramStreamProblem(StreamProblemStage.SessionStart, TgConnection.Updating, true)
        assertTrue(TelegramStreamProblems.shouldSend(problem, 1_000_000L))
        assertFalse(TelegramStreamProblems.shouldSend(problem, 1_000_000L + 60_000))
        assertTrue(TelegramStreamProblems.shouldSend(problem, 1_000_000L + 10 * 60_000))
        // Another origin is its own issue.
        assertTrue(TelegramStreamProblems.shouldSend(problem.copy(deviceOnline = false), 1_000_000L + 60_000))
    }
}
