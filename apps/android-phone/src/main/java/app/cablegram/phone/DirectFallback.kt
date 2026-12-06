package app.cablegram.phone

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

// Shared by apps/android-phone and apps/android-tv. Keep both copies identical except the package line.

/**
 * A second way to the Cablegram server when the first can't be reached. `api.cablegram.app` goes through Cloudflare,
 * and some networks block Cloudflare's shared addresses (Spanish ISPs do during LaLiga matches). `api-direct` is the
 * same server and API without Cloudflare in front.
 *
 * Only a failure to *connect* switches over, so a request that may have reached the server is never sent twice, and
 * server errors (4xx/5xx) never switch. After a switch, requests go direct for [stickyMs], then the main host is tried
 * again. Requests to any other host (a self-hosted server, Telegram, storage providers) are untouched.
 *
 * The main host gets [primaryConnectSeconds] per address instead of the client's usual timeout, so a block costs a few
 * seconds, not 20 (Cloudflare answers on two addresses). The switch is kept across app restarts through [persist] /
 * [restore], so a cold start during a block goes direct at once.
 */
class DirectFallback(
    private val primaryHost: String = PRIMARY_HOST,
    private val directHost: String = DIRECT_HOST,
    private val stickyMs: Long = 30 * 60_000L,
    private val primaryConnectSeconds: Int = 5,
    private val now: () -> Long = System::currentTimeMillis,
) : Interceptor {
    @Volatile private var directUntil = 0L

    /** Called with the new "go direct until" time (0 = main host again), for the app to save. */
    @Volatile var persist: (Long) -> Unit = {}

    /** The saved time from an earlier run; an expired one is ignored. */
    fun restore(until: Long) { if (until > now()) directUntil = until }

    private fun setDirectUntil(until: Long) {
        directUntil = until
        runCatching { persist(until) }
    }

    /** True while requests go to the direct host (for diagnostics). */
    val usingDirect: Boolean get() = now() < directUntil

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != primaryHost) return chain.proceed(request)
        if (usingDirect) {
            try {
                return chain.proceed(request.on(directHost))
            } catch (e: IOException) {
                // The direct host is unreachable too: the main one may be back.
                if (!e.failedToConnect() || chain.call().isCanceled()) throw e
                setDirectUntil(0L)
                return chain.proceed(request)
            }
        }
        try {
            return chain.withConnectTimeout(primaryConnectSeconds, TimeUnit.SECONDS).proceed(request)
        } catch (e: IOException) {
            if (!e.failedToConnect()) throw e
            // Even when this call can't be retried (cancelled or timed out as a whole), the next ones go direct.
            setDirectUntil(now() + stickyMs)
            if (chain.call().isCanceled()) throw e
            return try {
                chain.proceed(request.on(directHost))
            } catch (direct: IOException) {
                e.addSuppressed(direct)
                throw e
            }
        }
    }

    private fun Request.on(host: String): Request = newBuilder().url(url.newBuilder().host(host).build()).build()

    companion object {
        const val PRIMARY_HOST = "api.cablegram.app"
        const val DIRECT_HOST = "api-direct.cablegram.app"

        /** The one instance every client shares, so one blocked request moves all of them. */
        val shared = DirectFallback()
    }
}

/**
 * Whether the request never reached the server: name lookup or connection failed. OkHttp may report a connect timeout
 * as a closed socket with the timeout attached as a suppressed exception, so causes and suppressed ones are searched.
 */
internal fun IOException.failedToConnect(): Boolean =
    generateSequence<Throwable>(this) { it.cause }.take(8).any { t -> t.isConnectFailure() || t.suppressed.any { it.isConnectFailure() } }

private fun Throwable.isConnectFailure(): Boolean = when (this) {
    is UnknownHostException, is ConnectException, is NoRouteToHostException -> true
    is SocketTimeoutException -> message.orEmpty().let { it.startsWith("failed to connect") || it.startsWith("connect timed out") || it.startsWith("Connect timed out") }
    else -> false
}
