package app.cablegram

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.cablegram.telegram.PasswordSeal
import app.cablegram.telegram.ProxyTransfer
import app.cablegram.telegram.TelegramProxy
import java.util.UUID

/**
 * The TV side of a Telegram proxy (issue #242): whether Settings → Telegram proxy is open, and the proxy a phone sent.
 * "Get from phone" makes a one-time key and shows it as a QR; only a proxy sealed to that key, for that request, is accepted,
 * and only after the viewer confirms it ([received]).
 */
object TvProxyRequests {
    /** The proxy panel is open, over whatever screen; it can be opened before this TV is paired or signed in. */
    var panelOpen by mutableStateOf(false)

    /** A proxy from the phone, waiting for the viewer to accept it. */
    var received by mutableStateOf<TelegramProxy?>(null)

    private var pending: Pair<String, PasswordSeal.TvKeys>? = null

    /** The QR text for a new request from this TV ([deviceId] is how the phone addresses it). Replaces an earlier request. */
    fun start(deviceId: String): String {
        val requestId = UUID.randomUUID().toString()
        val keys = PasswordSeal.newTvKeys()
        pending = requestId to keys
        return ProxyTransfer.keyLink(ProxyTransfer.KeyLink(deviceId, requestId, keys.publicKey))
    }

    /** The QR is gone: a proxy sealed to it is no longer accepted. */
    fun stop() { pending = null }

    /** The phone's `telegram_proxy` command. True when it was for the QR on screen and opened; the viewer is then asked. */
    fun receive(requestId: String, sealed: String): Boolean {
        val (id, keys) = pending ?: return false
        if (id != requestId) return false
        val proxy = ProxyTransfer.open(keys, requestId, sealed) ?: return false
        pending = null
        received = proxy
        return true
    }
}
