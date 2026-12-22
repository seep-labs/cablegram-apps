package app.cablegram.telegram

import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

// Shared by apps/android-phone and apps/android-tv (issue #242). Keep both copies identical.

/**
 * Moving a proxy from the phone to the owner's TV without the control plane being able to read it:
 *  1. the TV makes a one-time key pair and shows [keyLink] as a QR (the QR is the trusted channel: whoever scans it sees the TV);
 *  2. the phone scans it, [seal]s the proxy to that key and sends it as the [COMMAND] remote command to that TV;
 *  3. the TV [open]s it with the private key it kept, and asks before using it.
 * The control plane relays and briefly stores only the sealed bytes. Sealing is [PasswordSeal]'s, with request ids prefixed "proxy:"
 * so a sealed proxy can never be taken for a sealed password, or the other way round.
 */
object ProxyTransfer {
    const val COMMAND = "telegram_proxy"
    const val ARG_REQUEST = "request_id"
    const val ARG_SEALED = "sealed"

    /** What the TV's QR carries. [publicKey] is base64 SPKI, as [PasswordSeal.TvKeys.publicKey] gives it. */
    data class KeyLink(val deviceId: String, val requestId: String, val publicKey: String)

    fun keyLink(link: KeyLink): String =
        "cablegram://proxy-key?d=${enc(link.deviceId)}&r=${enc(link.requestId)}&k=${Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getDecoder().decode(link.publicKey))}"

    fun parseKeyLink(text: String): KeyLink? = runCatching {
        val trimmed = text.trim()
        if (!trimmed.startsWith("cablegram://proxy-key?")) return null
        val params = trimmed.substringAfter('?').split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
        val key = Base64.getEncoder().encodeToString(Base64.getUrlDecoder().decode(params["k"].orEmpty()))
        KeyLink(params["d"].orEmpty(), params["r"].orEmpty(), key).takeIf { it.deviceId.isNotBlank() && it.requestId.isNotBlank() && key.isNotBlank() }
    }.getOrNull()

    /** Phone: the proxy sealed for the TV that showed [link]. Sent turned on: the TV asks before it uses it. */
    fun seal(link: KeyLink, proxy: TelegramProxy): String =
        PasswordSeal.seal(link.publicKey, scope(link.requestId), proxy.copy(enabled = true).toJson())

    /** TV: the proxy, or null when [sealed] wasn't made for these keys and [requestId], or isn't a proxy. */
    fun open(keys: PasswordSeal.TvKeys, requestId: String, sealed: String): TelegramProxy? =
        PasswordSeal.open(keys, scope(requestId), sealed)?.let(TelegramProxy::fromJson)?.takeIf { it.problem == null }

    private fun scope(requestId: String) = "proxy:$requestId"
    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
}
