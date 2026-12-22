package app.cablegram.telegram

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.Collections
import java.util.WeakHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Shared by apps/android-phone and apps/android-tv (issue #242). Keep both copies identical.

/**
 * The device's Telegram proxy, and every Telegram client that should use it. A client attaches once TDLib has its parameters
 * ([TdlibTelegramApi.start]) and gets the saved proxy then; a change reaches the open ones at once.
 */
object TelegramProxies {
    private val _saved = MutableStateFlow<TelegramProxy?>(null)
    /** The saved proxy, on or off; null when there is none. */
    val saved: StateFlow<TelegramProxy?> = _saved.asStateFlow()
    /** The proxy Telegram connections go through now. */
    val active: TelegramProxy? get() = _saved.value?.takeIf { it.enabled }

    private val clients: MutableSet<TelegramApi> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    @Volatile private var store: TelegramProxyStore? = null

    /** Reads the saved proxy; call once when the app starts, before any Telegram client. */
    fun load(context: Context) {
        val s = store ?: TelegramProxyStore(context.applicationContext).also { store = it }
        _saved.value = s.read()
    }

    /** Saves [proxy] (null removes it) and switches the open clients over. Returns the first client's error, if any. */
    suspend fun save(proxy: TelegramProxy?): Throwable? {
        store?.write(proxy)
        _saved.value = proxy
        return applyToAll()
    }

    internal fun attach(api: TelegramApi) { clients.add(api) }
    internal fun detach(api: TelegramApi) { clients.remove(api) }

    private suspend fun applyToAll(): Throwable? {
        val open = synchronized(clients) { clients.toList() }
        var failure: Throwable? = null
        for (api in open) {
            runCatching { withTimeout(PING_TIMEOUT_MS) { api.useProxy(active) } }.onFailure { if (failure == null) failure = it }
        }
        return failure
    }

    /**
     * How long Telegram takes to answer through [proxy], in milliseconds. A running client asks TDLib, which also checks an MTProto proxy
     * end to end; with none, [ProxyProbe] asks the proxy itself. Fails after [PING_TIMEOUT_MS] rather than waiting forever.
     */
    suspend fun ping(proxy: TelegramProxy): Result<Long> = runCatching {
        val open = synchronized(clients) { clients.firstOrNull() }
        withTimeout(PING_TIMEOUT_MS) {
            if (open != null) open.pingProxy(proxy)
            else withContext(Dispatchers.IO) { runInterruptible { ProxyProbe.probe(proxy, timeoutMs = (PING_TIMEOUT_MS - 1_000).toInt()) } }
        }
    }

    const val PING_TIMEOUT_MS = 15_000L
}

/** The saved proxy, encrypted with an Android Keystore key: a backup or a plain read of the preferences doesn't reveal it. */
internal class TelegramProxyStore(context: Context) {
    private val prefs = context.getSharedPreferences("cablegram_telegram_proxy", Context.MODE_PRIVATE)

    fun read(): TelegramProxy? = runCatching {
        val sealed = prefs.getString(KEY, null) ?: return null
        val raw = Base64.decode(sealed, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, IV_LENGTH))
        TelegramProxy.fromJson(String(cipher.doFinal(raw, IV_LENGTH, raw.size - IV_LENGTH), Charsets.UTF_8))
    }.getOrNull()

    fun write(proxy: TelegramProxy?) {
        if (proxy == null) { prefs.edit().remove(KEY).apply(); return }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val body = cipher.doFinal(proxy.toJson().toByteArray(Charsets.UTF_8))
        prefs.edit().putString(KEY, Base64.encodeToString(cipher.iv + body, Base64.NO_WRAP)).apply()
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey()
    }

    private companion object {
        const val KEY = "proxy"
        const val ALIAS = "cablegram_telegram_proxy"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
    }
}
