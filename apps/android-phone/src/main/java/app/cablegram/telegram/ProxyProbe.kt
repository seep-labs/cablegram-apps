package app.cablegram.telegram

import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64

// Shared by apps/android-phone and apps/android-tv (issue #242). Keep both copies identical.

/**
 * "Test" without a running Telegram client (before sign-in, or before TDLib has its parameters): asks the proxy itself to reach
 * Telegram. SOCKS5 and HTTP proxies are asked to connect to one of Telegram's data centres, so a pass means Telegram is reachable
 * through them. An MTProto proxy speaks Telegram's own protocol, which only TDLib does: there a pass means the proxy answers.
 */
internal object ProxyProbe {
    /** Telegram's data centre 2, the one TDLib starts with. */
    const val TELEGRAM_DC = "149.154.167.51"
    const val TELEGRAM_PORT = 443

    /** Milliseconds until the proxy confirmed the connection; throws when it didn't within [timeoutMs]. Blocking: call off the main thread. */
    fun probe(proxy: TelegramProxy, timeoutMs: Int = 10_000, target: Pair<String, Int> = TELEGRAM_DC to TELEGRAM_PORT): Long {
        val started = System.nanoTime()
        Socket().use { socket ->
            socket.connect(InetSocketAddress(proxy.server.trim(), proxy.port), timeoutMs)
            socket.soTimeout = timeoutMs
            when (proxy.type) {
                TelegramProxy.Type.MTPROTO -> Unit
                TelegramProxy.Type.SOCKS5 -> socks5(socket, proxy, target)
                TelegramProxy.Type.HTTP -> httpConnect(socket, proxy, target)
            }
        }
        return (System.nanoTime() - started) / 1_000_000
    }

    private fun socks5(socket: Socket, proxy: TelegramProxy, target: Pair<String, Int>) {
        val out = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())
        val withPassword = proxy.username.isNotEmpty()
        out.write(if (withPassword) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
        out.flush()
        val greeting = ByteArray(2).also(input::readFully)
        check(greeting[0].toInt() == 5) { "not a SOCKS5 proxy" }
        when (greeting[1].toInt()) {
            0 -> Unit
            2 -> {
                val user = proxy.username.toByteArray(Charsets.UTF_8)
                val pass = proxy.password.toByteArray(Charsets.UTF_8)
                out.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass)
                out.flush()
                val auth = ByteArray(2).also(input::readFully)
                check(auth[1].toInt() == 0) { "proxy refused the username or password" }
            }
            else -> error("proxy wants an unsupported sign-in")
        }
        val host = target.first.toByteArray(Charsets.US_ASCII)
        out.write(byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host + byteArrayOf((target.second shr 8).toByte(), target.second.toByte()))
        out.flush()
        val reply = ByteArray(4).also(input::readFully)
        check(reply[1].toInt() == 0) { "proxy couldn't reach Telegram (${reply[1]})" }
    }

    private fun httpConnect(socket: Socket, proxy: TelegramProxy, target: Pair<String, Int>) {
        val authority = "${target.first}:${target.second}"
        val auth = if (proxy.username.isEmpty()) "" else
            "Proxy-Authorization: Basic ${Base64.getEncoder().encodeToString("${proxy.username}:${proxy.password}".toByteArray())}\r\n"
        socket.getOutputStream().apply { write("CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n$auth\r\n".toByteArray()); flush() }
        val status = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1).readLine().orEmpty()
        check(status.split(' ').getOrNull(1) == "200") { "proxy couldn't reach Telegram ($status)" }
    }
}
