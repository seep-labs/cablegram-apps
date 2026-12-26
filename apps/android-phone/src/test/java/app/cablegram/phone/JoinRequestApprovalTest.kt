package app.cablegram.phone

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class JoinRequestApprovalTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
    }

    @After
    fun tearDown() = server.shutdown()

    private fun client() = CatalogClient(server.url("/").toString(), null)

    private suspend fun pending(request: String): PendingApproval {
        server.enqueue(MockResponse().setBody("""{"requests":[$request]}"""))
        return client().fetchPendingJoinRequests("t").single().also { server.takeRequest() }
    }

    private suspend fun answer(approval: PendingApproval, allow: Boolean): Pair<String?, String> {
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        assertTrue(client().answerApproval("t", approval, allow))
        return server.takeRequest().let { it.path to it.body.readUtf8() }
    }

    @Test
    fun `allowing a phone sends the code that was shown, denying sends none`() = runTest {
        val approval = pending("""{"id":"j1","device_name":"Pixel","short_code":"654321"}""")
        assertEquals("654321", approval.joinCode)
        assertEquals("/api/auth/join-requests/j1/approve" to """{"short_code":"654321"}""", answer(approval, allow = true))
        assertEquals("/api/auth/join-requests/j1/deny" to "{}", answer(approval, allow = false))
    }

    @Test
    fun `an open app keeps checking while nothing else does, and stops in the background`() = runTest {
        val open = MutableStateFlow(true)
        var watched = false
        var checks = 0
        backgroundScope.launch { checkWhileOpen(open, needed = { !watched }) { checks++ } }
        advanceTimeBy(18_500)
        assertEquals(3, checks)
        watched = true // a TV was paired: its service checks from now on
        advanceTimeBy(18_000)
        assertEquals(3, checks)
        watched = false
        open.value = false
        advanceTimeBy(60_000)
        assertEquals(3, checks)
        open.value = true
        advanceTimeBy(6_500)
        assertEquals(4, checks)
    }

    @Test
    fun `a server that sends no code still gets an answer`() = runTest {
        val approval = pending("""{"id":"j1","device_name":"Pixel"}""")
        assertNull(approval.joinCode)
        assertEquals("/api/auth/join-requests/j1/approve" to "{}", answer(approval, allow = true))
    }
}
