package app.cablegram.phone

import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
class SignInControllerTest {
    private val res = ApplicationProvider.getApplicationContext<android.content.Context>().resources

    private lateinit var server: MockWebServer
    private val signedIn = mutableListOf<PhonePairResponse>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun controller() = SignInController(
        client = { CatalogClient(server.url("/").toString(), null) },
        signedIn = { signedIn += it },
        resources = { res },
        deviceName = { "Phone" },
    )

    private fun json(status: Int, body: String) = MockResponse().setResponseCode(status).setBody(body)

    private val legal = """{"terms":{"version":"2026-10-15","url":"t"},"privacy":{"version":"2026-10-16","url":"p"}}"""

    @Test
    fun `a known email signs in with the code`() = runTest {
        server.enqueue(json(202, """{"sent":true}"""))
        server.enqueue(json(200, """{"access_token":"a1","refresh_token":"r1","household_id":"h1","display_name":"Home"}"""))
        val c = controller()
        c.requestCode(" ana@b.co ")
        assertEquals(SignInStep.Code("ana@b.co"), c.step)
        assertEquals("""{"email":"ana@b.co"}""", server.takeRequest().body.readUtf8())
        c.verifyCode("123456")
        val verify = server.takeRequest()
        assertEquals("/api/auth/email-code/verify", verify.path)
        assertEquals("""{"email":"ana@b.co","code":"123456"}""", verify.body.readUtf8())
        assertEquals("a1", signedIn.single().token)
        assertEquals("h1", signedIn.single().householdId)
        assertEquals(SignInStep.Start, c.step)
    }

    @Test
    fun `a new person creates the account with the Terms versions and the age confirmed`() = runTest {
        server.enqueue(json(202, """{"sent":true}"""))
        server.enqueue(json(200, """{"status":"signup_required","signup_ticket":"t-1","email":"new@b.co"}"""))
        server.enqueue(json(200, legal))
        server.enqueue(json(201, """{"access_token":"a1","refresh_token":"r1","display_name":"Sam"}"""))
        val c = controller()
        c.requestCode("new@b.co")
        c.verifyCode("123456")
        assertEquals(SignInStep.CreateAccount("t-1", "new@b.co", ""), c.step)
        assertTrue("nobody is signed in before Create account", signedIn.isEmpty())
        c.createAccount(" Sam ")
        repeat(3) { server.takeRequest() }
        val signup = server.takeRequest()
        assertEquals("/api/auth/signup", signup.path)
        assertEquals(
            """{"signup_ticket":"t-1","name":"Sam","accepted":{"terms_version":"2026-10-15","privacy_version":"2026-10-16"},"age_confirmed":true}""",
            signup.body.readUtf8(),
        )
        assertEquals("Sam", signedIn.single().displayName)
    }

    @Test
    fun `Google sends the token and nonce, and a new Google person keeps their name`() = runTest {
        server.enqueue(json(200, """{"status":"signup_required","signup_ticket":"t-2","email":"g@gmail.com","name":"Ana Lima"}"""))
        val c = controller()
        c.google("id-token", "nonce-1")
        assertEquals("""{"id_token":"id-token","nonce":"nonce-1"}""", server.takeRequest().body.readUtf8())
        assertEquals(SignInStep.CreateAccount("t-2", "g@gmail.com", "Ana Lima"), c.step)
    }

    @Test
    fun `a wrong code stays on the code screen with a clear message`() = runTest {
        server.enqueue(json(202, """{"sent":true}"""))
        server.enqueue(json(400, """{"error":"invalid_code"}"""))
        val c = controller()
        c.requestCode("ana@b.co")
        c.verifyCode("000000")
        assertEquals(SignInStep.Code("ana@b.co"), c.step)
        assertEquals("That code isn't right. Check the email and try again.", c.message)
    }

    @Test
    fun `an expired ticket goes back to the start`() = runTest {
        server.enqueue(json(200, """{"status":"signup_required","signup_ticket":"t-3","email":"x@b.co"}"""))
        server.enqueue(json(200, legal))
        server.enqueue(json(401, """{"error":"invalid_signup_ticket"}"""))
        val c = controller()
        c.google("id", "nonce-2")
        c.createAccount("X")
        assertEquals(SignInStep.Start, c.step)
        assertEquals("That took too long. Start again.", c.message)
    }

    @Test
    fun `a setup code signs the first phone in`() = runTest {
        server.enqueue(json(201, """{"access_token":"a1","refresh_token":"r1","household_id":"h1","device_id":"d1","display_name":"Home"}"""))
        val c = controller()
        c.claimSetupCode(" 123456 ")
        val claim = server.takeRequest()
        assertEquals("/api/auth/setup/claim", claim.path)
        assertEquals("""{"code":"123456","device_name":"Phone"}""", claim.body.readUtf8())
        assertEquals("d1", signedIn.single().phoneDeviceId)
    }

    @Test
    fun `claim setup code rate limit maps to too many tries`() = runTest {
        server.enqueue(json(429, """{"error":"too_many_setup_attempts"}"""))
        val c = controller()
        c.claimSetupCode("123456")
        assertEquals(res.getString(R.string.ui_too_many_tries_wait_a_while_and_try_again_114288), c.message)
    }

    @Test
    fun `claim setup code generic 429 maps to too many tries`() = runTest {
        server.enqueue(json(429, """{"error":"rate_limited"}"""))
        val c = controller()
        c.claimSetupCode("123456")
        assertEquals(res.getString(R.string.ui_too_many_tries_wait_a_while_and_try_again_114288), c.message)
    }

    @Test
    fun `a join request waits, then signs in once approved`() = runTest {
        server.enqueue(json(201, """{"id":"j1","short_code":"654321","poll_secret":"s","expires_at":"x"}"""))
        server.enqueue(json(200, """{"id":"j1","status":"pending"}"""))
        server.enqueue(json(200, """{"id":"j1","status":"approved","access_token":"a2","refresh_token":"r2","household_id":"h1","device_id":"d2"}"""))
        val c = controller()
        c.requestJoin()
        assertEquals(SignInStep.JoinWait("j1", "s", "654321"), c.step)
        assertTrue(c.pollJoin())
        assertTrue(!c.pollJoin())
        assertEquals("a2", signedIn.single().token)
        assertEquals(SignInStep.Start, c.step)
    }

    @Test
    fun `methods without Google offer only the email code`() = runTest {
        server.enqueue(json(404, """{"error":"not_found"}"""))
        server.enqueue(json(200, """{"google":null,"email_code":true}"""))
        server.enqueue(json(200, legal))
        val c = controller()
        c.load()
        assertNull(c.methods?.google)
        assertEquals("p", c.documents.privacy.url)
    }

    @Test
    fun `a slow answer from the previous server does not undo joining a Community server`() = runTest {
        val hosted = MockWebServer().apply { start() }
        try {
            hosted.enqueue(json(200, """{"api_version":1,"edition":"hosted","auth":{"mode":"account"}}""").setHeadersDelay(500, TimeUnit.MILLISECONDS))
            hosted.enqueue(json(200, """{"mode":"account","email_code":true}"""))
            hosted.enqueue(json(200, legal))
            server.enqueue(json(200, """{"api_version":1,"edition":"community","auth":{"mode":"device"}}"""))
            server.enqueue(json(200, """{"mode":"device","email_code":false}"""))
            server.enqueue(json(200, legal))
            var base = hosted.url("/").toString()
            val c = SignInController(client = { CatalogClient(base, null) }, signedIn = { signedIn += it }, resources = { res }, deviceName = { "Phone" })
            val slow = async(start = CoroutineStart.UNDISPATCHED) { c.load() }
            base = server.url("/").toString()
            c.serverChanged()
            c.load()
            slow.await()
            assertTrue("the Community server's device sign-in stays", c.deviceMode)
            assertEquals("device", c.methods?.mode)
        } finally {
            hosted.shutdown()
        }
    }

    private val telegramStart = """{"id":"s1","bot_username":"Bot","deep_link":"https://t.me/Bot?start=ph_x","poll_token":"pt","expires_at":"x"}"""

    @Test
    fun `Telegram sign-in waits for Start and Allow, then signs in`() = runTest {
        server.enqueue(json(201, telegramStart))
        server.enqueue(json(200, """{"status":"pending"}"""))
        server.enqueue(json(200, """{"status":"waiting_confirm"}"""))
        server.enqueue(json(200, """{"status":"signed_in","access_token":"a1","refresh_token":"r1","household_id":"h1","display_name":"Home"}"""))
        val c = controller()
        assertEquals("https://t.me/Bot?start=ph_x", c.startTelegram())
        val start = server.takeRequest()
        assertEquals("/api/auth/telegram/start", start.path)
        assertEquals("""{"platform":"android","device_label":"Phone"}""", start.body.readUtf8())
        assertEquals(SignInStep.TelegramWait("s1", "pt", "https://t.me/Bot?start=ph_x"), c.step)

        assertTrue(c.pollTelegram())
        val poll = server.takeRequest()
        assertEquals("/api/auth/telegram/status/s1", poll.path)
        assertEquals("Bearer pt", poll.getHeader("Authorization"))
        assertTrue(c.pollTelegram())
        assertEquals(true, (c.step as SignInStep.TelegramWait).confirming)
        assertEquals(false, c.pollTelegram())
        assertEquals("a1", signedIn.single().token)
        assertEquals(SignInStep.Start, c.step)
    }

    @Test
    fun `a new Telegram account goes to Create your account without an email`() = runTest {
        server.enqueue(json(201, telegramStart))
        server.enqueue(json(200, """{"status":"signup_required","signup_ticket":"t1","name":"Max"}"""))
        val c = controller()
        c.startTelegram()
        assertEquals(false, c.pollTelegram())
        assertEquals(SignInStep.CreateAccount("t1", "", "Max"), c.step)
    }

    @Test
    fun `Don't allow, expiry and a used result end the Telegram sign-in with a message`() = runTest {
        for (reply in listOf(json(200, """{"status":"denied"}"""), json(200, """{"status":"expired"}"""), json(410, """{"error":"used"}"""))) {
            server.enqueue(json(201, telegramStart))
            server.enqueue(reply)
            val c = controller()
            c.startTelegram()
            assertEquals(false, c.pollTelegram())
            assertEquals(SignInStep.Start, c.step)
            assertTrue(c.message != null)
        }
        assertTrue(signedIn.isEmpty())
    }

    @Test
    fun `an answer that arrives after Cancel is ignored`() = runTest {
        server.enqueue(json(201, telegramStart))
        server.enqueue(json(200, """{"status":"signed_in","access_token":"a1"}""").setHeadersDelay(300, TimeUnit.MILLISECONDS))
        val c = controller()
        c.startTelegram()
        val polling = async(start = CoroutineStart.UNDISPATCHED) { c.pollTelegram() }
        c.back()
        assertEquals(false, polling.await())
        assertTrue(signedIn.isEmpty())
    }

    @Test
    fun `coming back while the signed-in answer is on its way keeps it`() = runBlocking {
        server.enqueue(json(201, telegramStart))
        server.enqueue(json(200, """{"status":"signed_in","access_token":"a1"}""").setHeadersDelay(500, TimeUnit.MILLISECONDS))
        server.enqueue(json(410, """{"error":"used"}""")) // what a second look would get
        val c = controller()
        c.startTelegram()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { c.waitForTelegram() }
        delay(150)
        c.telegramResumed()
        withTimeout(5_000) { waiting.await() }
        assertEquals("a1", signedIn.single().token)
        assertNull(c.message)
        assertEquals("the answer is asked for once", 2, server.requestCount)
    }

    @Test
    fun `coming back looks at once instead of after the pause`() = runBlocking {
        server.enqueue(json(201, telegramStart))
        server.enqueue(json(200, """{"status":"waiting_confirm"}"""))
        server.enqueue(json(200, """{"status":"signed_in","access_token":"a1"}"""))
        val c = controller()
        c.startTelegram()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { c.waitForTelegram() }
        delay(500)
        assertEquals("still pausing", 2, server.requestCount)
        c.telegramResumed()
        withTimeout(1_000) { waiting.await() }
        assertEquals("a1", signedIn.single().token)
    }

    @Test
    fun `no bot on the server says so and stays on the start screen`() = runTest {
        server.enqueue(json(503, """{"error":"telegram_bot_unavailable"}"""))
        val c = controller()
        assertNull(c.startTelegram())
        assertEquals(SignInStep.Start, c.step)
        assertEquals(res.getString(R.string.telegram_sign_in_unavailable), c.message)
    }

    @Test
    fun `methods expose the Telegram bot`() = runTest {
        server.enqueue(json(200, """{"api_version":1,"edition":"hosted","auth":{"mode":"account"}}"""))
        server.enqueue(json(200, """{"mode":"account","email_code":true,"telegram_bot":{"username":"CablegramLoginBot"}}"""))
        server.enqueue(json(200, legal))
        val c = controller()
        c.load()
        assertEquals("CablegramLoginBot", c.methods?.telegramBot?.username)
    }
}
