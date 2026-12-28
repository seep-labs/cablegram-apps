package app.cablegram.phone

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RelayAvailabilityTest {
    private var lookups = 0
    private var answer: ServerCapabilities? = null
    private val availability = RelayAvailability { lookups++; answer }

    @Test
    fun `a server without a relay is asked once and never connected to`() = runBlocking {
        answer = ServerCapabilities(features = ServerFeatures.HostedDefault.copy(relay = false))
        repeat(3) { assertNull(availability.url("http://192.168.1.5:3000")) }
        assertEquals(1, lookups)
    }

    @Test
    fun `a hosted or older server keeps its relay`() = runBlocking {
        answer = ServerCapabilities.HostedDefault
        repeat(3) { assertEquals("wss://api.example/relay/v1/phone", availability.url("https://api.example")) }
        assertEquals(1, lookups)
    }

    @Test
    fun `an unreachable server is tried and asked again`() = runBlocking {
        assertEquals("wss://api.example/relay/v1/phone", availability.url("https://api.example"))
        answer = ServerCapabilities(features = ServerFeatures.HostedDefault.copy(relay = false))
        assertNull(availability.url("https://api.example"))
    }

    @Test
    fun `each server has its own answer`() = runBlocking {
        answer = ServerCapabilities(features = ServerFeatures.HostedDefault.copy(relay = false))
        assertNull(availability.url("http://192.168.1.5:3000"))
        answer = ServerCapabilities.HostedDefault
        assertEquals("wss://api.example/relay/v1/phone", availability.url("https://api.example"))
    }
}
