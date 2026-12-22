package app.cablegram.telegram

import java.net.URLDecoder
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Shared by apps/android-phone and apps/android-tv (issue #242). Keep both copies identical.

/**
 * A proxy for Cablegram's Telegram connections, for places where Telegram is blocked. Kept on the device only
 * ([TelegramProxyStore]); it reaches another device only when the owner sends it to their own TV, sealed to that TV.
 */
@Serializable
data class TelegramProxy(
    val type: Type,
    val server: String,
    val port: Int,
    /** MTProto only: the proxy's secret, hex or base64 as Telegram links carry it. */
    val secret: String = "",
    /** SOCKS5 and HTTP only, both optional. */
    val username: String = "",
    val password: String = "",
    /** Off keeps the proxy saved but connects directly. */
    val enabled: Boolean = true,
) {
    @Serializable
    enum class Type {
        @SerialName("mtproto") MTPROTO,
        @SerialName("socks5") SOCKS5,
        @SerialName("http") HTTP,
    }

    /** What is wrong with it, or null when TDLib can be given it. TDLib still checks the secret itself. */
    val problem: Problem?
        get() = when {
            server.isBlank() || server.length > 253 || server.any { it.isWhitespace() || it == '/' } -> Problem.SERVER
            port !in 1..65535 -> Problem.PORT
            type == Type.MTPROTO && !validSecret(secret) -> Problem.SECRET
            else -> null
        }

    enum class Problem { SERVER, PORT, SECRET }

    /** "server:port", for lists and confirmations. Never logged. */
    val address: String get() = if (server.contains(':')) "[$server]:$port" else "$server:$port"

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun fromJson(text: String): TelegramProxy? = runCatching { json.decodeFromString(serializer(), text) }.getOrNull()

        /** Hex (32 characters, or longer with the dd/ee prefixes) or base64url, as Telegram's own apps accept. */
        internal fun validSecret(secret: String): Boolean {
            val s = secret.trim()
            if (s.length < 32 || s.length > 512) return false
            return s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } ||
                s.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' || it == '+' || it == '/' || it == '=' }
        }

        /**
         * A proxy from a Telegram proxy link: `tg://proxy?server=…&port=…&secret=…`, `tg://socks?server=…&port=…&user=…&pass=…`,
         * or the same as `https://t.me/proxy?…` / `t.me/socks?…` (telegram.me too). Text around the link is ignored, so a pasted
         * message works. Null when there is no such link.
         */
        fun fromLink(text: String): TelegramProxy? {
            val link = LINK.find(text)?.value ?: return null
            val kind = KIND.find(link)?.groupValues?.get(1)?.lowercase() ?: return null
            val query = link.substringAfter('?', "").substringBefore('#')
            val params = query.split('&').filter { it.isNotEmpty() }.associate { part ->
                val key = part.substringBefore('=').lowercase()
                key to runCatching { URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrDefault("")
            }
            val server = params["server"]?.trim().orEmpty()
            val port = params["port"]?.trim()?.toIntOrNull() ?: return null
            if (server.isEmpty()) return null
            return if (kind == "proxy") {
                // An MTProto link's secret travels base64-encoded with '+' turned into ' ' by URL decoding; put it back.
                TelegramProxy(Type.MTPROTO, server, port, secret = params["secret"].orEmpty().trim().replace(' ', '+'))
            } else {
                TelegramProxy(Type.SOCKS5, server, port, username = params["user"].orEmpty(), password = params["pass"].orEmpty())
            }
        }

        private val LINK = Regex("""(?i)(?:tg://|tg:|(?:https?://)?(?:www\.)?(?:t|telegram)\.me/)(?:proxy|socks)\?\S+""")
        private val KIND = Regex("""(?i)(?:tg://|tg:|(?:t|telegram)\.me/)(proxy|socks)\?""")
    }
}
