package app.cablegram.phone

import app.cablegram.telegram.FakeTelegramApi
import app.cablegram.telegram.TelegramRole
import app.cablegram.telegram.TelegramSession
import app.cablegram.telegram.TelegramState
import app.cablegram.telegram.TgAuthState
import app.cablegram.telegram.TgParameters
import app.cablegram.telegram.TgUser
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramFinisherTest {
    private val params = TgParameters("db", "files", ByteArray(32), 1, "hash", "Model", "Android", "test")

    private fun TestScope.session(api: FakeTelegramApi) =
        TelegramSession(api, TelegramRole.Phone, { params }, backgroundScope).also { it.start(); runCurrent() }

    @Test
    fun `a sign-in on a new session is finished although the old session's job still waits`() = runTest {
        val finished = mutableListOf<TelegramSession>()
        val finisher = TelegramFinisher(backgroundScope) { s, _ -> finished += s }
        val old = session(FakeTelegramApi())
        finisher.ensure(old); runCurrent()

        val api = FakeTelegramApi()
        val new = session(api)
        finisher.ensure(new); runCurrent()
        api.authStates.emit(TgAuthState.Ready); runCurrent()
        assertEquals(listOf(new), finished)
    }

    @Test
    fun `a sign-in is finished although an earlier attempt on the same session gave up`() = runTest {
        val finished = mutableListOf<TelegramSession>()
        val finisher = TelegramFinisher(backgroundScope) { s, _ -> finished += s }
        val api = FakeTelegramApi()
        val session = session(api)
        finisher.replace(session) { /* the TV never approved: gives up */ }; runCurrent()
        api.authStates.emit(TgAuthState.Ready); runCurrent()
        assertTrue(finished.isEmpty())

        finisher.ensure(session); runCurrent()
        assertEquals(listOf(session), finished)
    }

    @Test
    fun `asking again for the same session does not start a second run`() = runTest {
        var runs = 0
        val finisher = TelegramFinisher(backgroundScope) { _, _ -> runs++; awaitCancellation() }
        val api = FakeTelegramApi()
        val session = session(api)
        finisher.ensure(session); finisher.ensure(session)
        api.authStates.emit(TgAuthState.Ready); runCurrent()
        finisher.ensure(session); runCurrent()
        assertEquals(1, runs)
    }

    @Test
    fun `the old run has cleaned up before the new one starts`() = runTest {
        val order = mutableListOf<String>()
        val finisher = TelegramFinisher(backgroundScope) { _, _ -> }
        finisher.replace(session(FakeTelegramApi())) { try { awaitCancellation() } finally { order += "old cleaned up" } }
        runCurrent()
        finisher.replace(session(FakeTelegramApi())) { order += "new started" }; runCurrent()
        assertEquals(listOf("old cleaned up", "new started"), order)
    }

    @Test
    fun `setup is pending only when signed in with nothing running, no link and no message`() {
        val ready = TelegramState.Ready(TgUser(42, "Test User"))
        assertTrue(telegramSetupPending(ready, linked = false, finishing = false, message = null))
        assertFalse(telegramSetupPending(ready, linked = true, finishing = false, message = null))
        assertFalse(telegramSetupPending(ready, linked = false, finishing = true, message = null))
        assertFalse(telegramSetupPending(ready, linked = false, finishing = false, message = "failed"))
        assertFalse(telegramSetupPending(TelegramState.NeedsPhoneNumber, linked = false, finishing = false, message = null))
    }
}
