package app.cablegram.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// Shared by apps/android-phone and apps/android-tv tests (issue #242). Keep both copies identical.

class TelegramProxyTest {
    private val secret = "ee1603010200010001fc030386e24c3add636c6f75642e636c6f7564666c6172652e636f6d"

    @Test
    fun `reads MTProto links in every form Telegram shares them`() {
        val expected = TelegramProxy(TelegramProxy.Type.MTPROTO, "proxy.example.org", 443, secret = secret)
        listOf(
            "tg://proxy?server=proxy.example.org&port=443&secret=$secret",
            "https://t.me/proxy?server=proxy.example.org&port=443&secret=$secret",
            "t.me/proxy?server=proxy.example.org&port=443&secret=$secret",
            "Try this one: https://telegram.me/proxy?port=443&secret=$secret&server=proxy.example.org thanks",
            "TG://PROXY?server=proxy.example.org&port=443&secret=$secret",
        ).forEach { assertEquals(it, expected, TelegramProxy.fromLink(it)) }
    }

    @Test
    fun `reads SOCKS5 links with and without credentials`() {
        assertEquals(
            TelegramProxy(TelegramProxy.Type.SOCKS5, "10.0.0.2", 1080, username = "me", password = "p&ss word"),
            TelegramProxy.fromLink("tg://socks?server=10.0.0.2&port=1080&user=me&pass=p%26ss%20word"),
        )
        assertEquals(TelegramProxy(TelegramProxy.Type.SOCKS5, "s.example", 9050), TelegramProxy.fromLink("https://t.me/socks?server=s.example&port=9050"))
    }

    @Test
    fun `ignores text that is no proxy link`() {
        listOf("", "hello", "https://t.me/cablegram", "tg://resolve?domain=x", "tg://proxy?server=a.b", "tg://proxy?port=1&secret=$secret")
            .forEach { assertNull(it, TelegramProxy.fromLink(it)) }
    }

    @Test
    fun `a base64 secret keeps its plus signs`() {
        val b64 = "7gAAAAAAAAAAAAAAAAAAAABnb29nbGUuY29t+/="
        assertEquals(b64, TelegramProxy.fromLink("tg://proxy?server=a.b&port=1&secret=$b64")?.secret)
    }

    @Test
    fun `checks what TDLib would reject`() {
        val ok = TelegramProxy(TelegramProxy.Type.MTPROTO, "a.example", 443, secret = secret)
        assertNull(ok.problem)
        assertEquals(TelegramProxy.Problem.SERVER, ok.copy(server = " ").problem)
        assertEquals(TelegramProxy.Problem.SERVER, ok.copy(server = "https://a.example").problem)
        assertEquals(TelegramProxy.Problem.PORT, ok.copy(port = 0).problem)
        assertEquals(TelegramProxy.Problem.PORT, ok.copy(port = 70000).problem)
        assertEquals(TelegramProxy.Problem.SECRET, ok.copy(secret = "abc").problem)
        assertEquals(TelegramProxy.Problem.SECRET, ok.copy(secret = "not a secret at all, has spaces!!!!!!").problem)
        assertNull(ok.copy(type = TelegramProxy.Type.SOCKS5, secret = "").problem)
    }

    @Test
    fun `survives a round trip through JSON, which is what a TV is sent`() {
        val proxy = TelegramProxy(TelegramProxy.Type.HTTP, "h.example", 8080, username = "u", password = "p", enabled = false)
        assertEquals(proxy, TelegramProxy.fromJson(proxy.toJson()))
        assertEquals("""{"type":"socks5","server":"s","port":1,"secret":"","username":"","password":"","enabled":true}""",
            TelegramProxy(TelegramProxy.Type.SOCKS5, "s", 1).toJson())
        assertNull(TelegramProxy.fromJson("{nope"))
    }

    @Test
    fun `shows IPv6 servers with brackets`() {
        assertEquals("[2001:db8::1]:443", TelegramProxy(TelegramProxy.Type.SOCKS5, "2001:db8::1", 443).address)
        assertEquals("a.b:1", TelegramProxy(TelegramProxy.Type.SOCKS5, "a.b", 1).address)
    }
}

class TelegramProxiesTest {
    @Test
    fun `a saved proxy reaches every open client, and turning it off connects them directly`() = kotlinx.coroutines.runBlocking {
        val a = FakeTelegramApi()
        val b = FakeTelegramApi()
        TelegramProxies.attach(a)
        TelegramProxies.attach(b)
        try {
            val proxy = TelegramProxy(TelegramProxy.Type.SOCKS5, "s.example", 1080)
            assertNull(TelegramProxies.save(proxy))
            assertNull(TelegramProxies.save(proxy.copy(enabled = false)))
            assertEquals(listOf(proxy, null), a.proxiesUsed)
            assertEquals(listOf(proxy, null), b.proxiesUsed)
            assertEquals(proxy.copy(enabled = false), TelegramProxies.saved.value)
            assertNull(TelegramProxies.active)
        } finally {
            TelegramProxies.detach(a)
            TelegramProxies.detach(b)
            TelegramProxies.save(null)
        }
    }

    @Test
    fun `a ping goes through a running client when there is one`() = kotlinx.coroutines.runBlocking {
        val open = FakeTelegramApi().apply { pingMillis = 87 }
        TelegramProxies.attach(open)
        try {
            assertEquals(87L, TelegramProxies.ping(TelegramProxy(TelegramProxy.Type.SOCKS5, "s", 1)).getOrNull())
        } finally { TelegramProxies.detach(open) }
    }

    @Test
    fun `without a client, a SOCKS5 proxy is asked to reach Telegram itself`() {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val asked = java.util.concurrent.CompletableFuture<String>()
            Thread {
                server.accept().use { s ->
                    val input = java.io.DataInputStream(s.getInputStream())
                    val out = s.getOutputStream()
                    input.readFully(ByteArray(3)); out.write(byteArrayOf(5, 0))
                    val head = ByteArray(5).also(input::readFully)
                    val host = String(ByteArray(head[4].toInt()).also(input::readFully))
                    val port = input.readUnsignedShort()
                    asked.complete("$host:$port")
                    out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)); out.flush()
                }
            }.start()
            val ms = ProxyProbe.probe(TelegramProxy(TelegramProxy.Type.SOCKS5, "127.0.0.1", server.localPort), timeoutMs = 3_000)
            assertEquals("${ProxyProbe.TELEGRAM_DC}:${ProxyProbe.TELEGRAM_PORT}", asked.get())
            assertEquals(true, ms >= 0)
        }
    }

    @Test
    fun `a proxy that refuses Telegram fails the test, and so does one that isn't there`() {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            Thread {
                server.accept().use { s -> s.getInputStream().read(ByteArray(512)); s.getOutputStream().write("HTTP/1.1 403 Forbidden\r\n\r\n".toByteArray()) }
            }.start()
            assertEquals(true, runCatching { ProxyProbe.probe(TelegramProxy(TelegramProxy.Type.HTTP, "127.0.0.1", server.localPort), timeoutMs = 3_000) }.isFailure)
        }
        val closed = java.net.ServerSocket(0).use { it.localPort }
        assertEquals(true, kotlinx.coroutines.runBlocking { TelegramProxies.ping(TelegramProxy(TelegramProxy.Type.MTPROTO, "127.0.0.1", closed, secret = "a".repeat(32))) }.isFailure)
    }
}

class ProxyTransferTest {
    private val proxy = TelegramProxy(TelegramProxy.Type.SOCKS5, "s.example", 1080, username = "u", password = "p", enabled = false)

    @Test
    fun `a TV's QR link reads back as the same key`() {
        val keys = PasswordSeal.newTvKeys()
        val link = ProxyTransfer.KeyLink("tv device/1", "req-1", keys.publicKey)
        val text = ProxyTransfer.keyLink(link)
        assertEquals(true, text.startsWith("cablegram://proxy-key?"))
        assertEquals(link, ProxyTransfer.parseKeyLink(text))
        assertNull(ProxyTransfer.parseKeyLink("cablegram://pair?x=1"))
        assertNull(ProxyTransfer.parseKeyLink("cablegram://proxy-key?d=&r=x&k=AA"))
    }

    @Test
    fun `only the TV that showed the key opens the proxy, for that request, and it arrives turned on`() {
        val keys = PasswordSeal.newTvKeys()
        val sealed = ProxyTransfer.seal(ProxyTransfer.KeyLink("tv", "req-1", keys.publicKey), proxy)
        assertEquals(proxy.copy(enabled = true), ProxyTransfer.open(keys, "req-1", sealed))
        assertNull(ProxyTransfer.open(keys, "req-2", sealed))
        assertNull(ProxyTransfer.open(PasswordSeal.newTvKeys(), "req-1", sealed))
        // Never mistaken for a sealed two-step password, nor the other way round.
        assertNull(PasswordSeal.open(keys, "req-1", sealed))
        assertNull(ProxyTransfer.open(keys, "req-1", PasswordSeal.seal(keys.publicKey, "req-1", proxy.toJson())))
    }
}
