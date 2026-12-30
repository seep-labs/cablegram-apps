package app.cablegram.phone

import java.net.BindException
import java.net.ServerSocket
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanPortRetryTest {
    @Test fun startsOnceTheOtherAppReleasesThePort() = runBlocking {
        val other = ServerSocket(0)
        val failures = mutableListOf<Throwable>()
        var attempts = 0
        var mine: ServerSocket? = null
        val starting = async {
            retryUntilStarted(20, failures::add) {
                attempts++
                mine = ServerSocket(other.localPort)
            }
        }
        withTimeout(5_000) { while (attempts < 3) delay(5) }
        assertFalse(starting.isCompleted)
        assertEquals("reported once, not on every attempt", 1, failures.size)
        assertTrue(failures.single() is BindException)
        other.close()
        withTimeout(5_000) { starting.await() }
        assertEquals(other.localPort, mine?.localPort)
        mine?.close()
        Unit
    }

    @Test fun aFreePortStartsAtOnceAndReportsNothing() = runBlocking {
        val failures = mutableListOf<Throwable>()
        var attempts = 0
        retryUntilStarted(60_000, failures::add) { attempts++ }
        assertEquals(1, attempts)
        assertTrue(failures.isEmpty())
    }
}
