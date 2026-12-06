package app.cablegram.phone

import java.io.IOException
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// Shared by apps/android-phone and apps/android-tv. Keep both copies identical except the package line.

/** The second way to the server when Cloudflare's address is blocked. */
class DirectFallbackTest {
    private lateinit var server: MockWebServer
    private var time = 1_000_000L
    /** Whether the main host "is blocked": its name lookup fails as an unreachable address would. */
    private var primaryBlocked = false
    private var directBlocked = false
    private val lookups = mutableListOf<String>()
    private val saved = mutableListOf<Long>()
    private val fallback = DirectFallback("primary.test", "direct.test", stickyMs = 60_000) { time }.also { f -> f.persist = { saved += it } }

    private val client = OkHttpClient.Builder()
        .addInterceptor(fallback)
        .readTimeout(300, TimeUnit.MILLISECONDS)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookups += hostname
                if (hostname == "primary.test" && primaryBlocked) throw UnknownHostException("blocked")
                if (hostname == "direct.test" && directBlocked) throw UnknownHostException("blocked")
                return listOf(InetAddress.getLoopbackAddress())
            }
        })
        .build()

    @Before fun setUp() { server = MockWebServer().apply { start(InetAddress.getLoopbackAddress(), 0) } }
    @After fun tearDown() { server.shutdown() }

    private fun url(host: String = "primary.test", path: String = "/api/x") = "http://$host:${server.port}$path"
    private fun get(host: String = "primary.test") = client.newCall(Request.Builder().url(url(host)).build()).execute().use { it.code }
    private fun hostOfLastRequest() = server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("Host")!!.substringBefore(':')

    @Test
    fun `a reachable main host is used and nothing switches`() {
        server.enqueue(MockResponse())
        assertEquals(200, get())
        assertEquals("primary.test", hostOfLastRequest())
        assertFalse(fallback.usingDirect)
    }

    @Test
    fun `an unreachable main host is retried on the direct host, and later requests go direct`() {
        primaryBlocked = true
        server.enqueue(MockResponse())
        server.enqueue(MockResponse())
        assertEquals(200, get())
        assertEquals("direct.test", hostOfLastRequest())
        assertTrue(fallback.usingDirect)
        lookups.clear()
        assertEquals(200, get())
        assertEquals("direct.test", hostOfLastRequest())
        assertFalse("no time lost on the blocked host", "primary.test" in lookups)
    }

    @Test
    fun `after a while the main host is tried again`() {
        primaryBlocked = true
        repeat(2) { server.enqueue(MockResponse()) }
        get(); hostOfLastRequest()
        primaryBlocked = false
        time += 60_001
        assertEquals(200, get())
        assertEquals("primary.test", hostOfLastRequest())
        assertFalse(fallback.usingDirect)
    }

    @Test
    fun `a server error is the server's answer and does not switch`() {
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(503, get())
        assertEquals(1, server.requestCount)
        assertFalse(fallback.usingDirect)
    }

    @Test
    fun `a request that may have reached the server is never sent twice`() {
        // Connected and sent, then no answer: a read timeout, not a connect failure.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse())
        val body = "{\"a\":1}".toRequestBody("application/json".toMediaType())
        assertThrows(IOException::class.java) { client.newCall(Request.Builder().url(url()).post(body).build()).execute().close() }
        assertEquals(1, server.requestCount)
        assertFalse(fallback.usingDirect)
    }

    @Test
    fun `the body and path reach the direct host unchanged`() {
        primaryBlocked = true
        server.enqueue(MockResponse())
        val body = "{\"title\":\"x\"}".toRequestBody("application/json".toMediaType())
        client.newCall(Request.Builder().url(url(path = "/api/catalog/items?q=1")).post(body).build()).execute().close()
        val seen = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/catalog/items?q=1", seen.path)
        assertEquals("{\"title\":\"x\"}", seen.body.readUtf8())
    }

    @Test
    fun `when the direct host fails too, the main host is tried again`() {
        primaryBlocked = true
        server.enqueue(MockResponse())
        get(); hostOfLastRequest()
        assertTrue(fallback.usingDirect)
        // The block lifts, and the direct host becomes unreachable: the same request goes to the main host.
        primaryBlocked = false
        directBlocked = true
        client.connectionPool.evictAll() // an open connection to the direct host would still work
        server.enqueue(MockResponse())
        assertEquals(200, get())
        assertEquals("primary.test", hostOfLastRequest())
        assertFalse(fallback.usingDirect)
    }

    @Test
    fun `the switch is saved and survives a restart, an expired one does not`() {
        primaryBlocked = true
        server.enqueue(MockResponse())
        get(); hostOfLastRequest()
        assertEquals(listOf(time + 60_000), saved)
        // A new process restores it: the first request goes direct without trying the blocked host.
        val restarted = DirectFallback("primary.test", "direct.test", stickyMs = 60_000) { time }.apply { restore(saved.last()) }
        assertTrue(restarted.usingDirect)
        val expired = DirectFallback("primary.test", "direct.test", stickyMs = 60_000) { time + 60_001 }.apply { restore(saved.last()) }
        assertFalse(expired.usingDirect)
    }

    @Test
    fun `switching back to the main host is saved too`() {
        primaryBlocked = true
        server.enqueue(MockResponse())
        get(); hostOfLastRequest()
        primaryBlocked = false
        directBlocked = true
        client.connectionPool.evictAll()
        server.enqueue(MockResponse())
        get(); hostOfLastRequest()
        assertEquals(0L, saved.last())
    }

    @Test
    fun `other hosts are never touched`() {
        primaryBlocked = true
        server.enqueue(MockResponse())
        assertEquals(200, get("nas.local"))
        assertEquals("nas.local", hostOfLastRequest())
        assertFalse(fallback.usingDirect)
    }

    @Test
    fun `only failures to connect count`() {
        assertTrue(UnknownHostException("x").failedToConnect())
        assertTrue(java.net.ConnectException("refused").failedToConnect())
        assertTrue(SocketTimeoutException("failed to connect to api.cablegram.app/188.114.97.5 (port 443) after 10000ms").failedToConnect())
        // How OkHttp reported the Movistar block on the Pixel (2026-12-06): a closed socket with the timeout suppressed.
        assertTrue(SocketException("Socket closed").apply { addSuppressed(SocketTimeoutException("failed to connect to api.cablegram.app/188.114.97.5 (port 443) after 10000ms")) }.failedToConnect())
        assertTrue(IOException("wrapper", java.net.ConnectException("refused")).failedToConnect())
        assertFalse(SocketTimeoutException("timeout").failedToConnect())
        assertFalse(SocketTimeoutException("Read timed out").failedToConnect())
        assertFalse(SSLHandshakeException("bad cert").failedToConnect())
        assertFalse(IOException("unexpected end of stream").failedToConnect())
    }
}
