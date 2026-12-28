package app.cablegram.phone

import java.io.IOException
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Every OkHttp client in the app starts here; HttpClientsTest fails on any other `OkHttpClient` construction.
 * Release builds permit cleartext so a self-hosted server on a home network works over plain HTTP. [PrivateCleartextOnly]
 * keeps everything else on HTTPS, which the network security config enforced before. [DirectFallback] reaches the
 * Cablegram server without Cloudflare when Cloudflare's address is blocked.
 *
 * They share one connection pool: most are built for a single request, and a pool of their own left each connection
 * open and unused for five minutes. Each keeps its own dispatcher, because subtitle search cancels everything on its own.
 */
fun cablegramHttpClient(): OkHttpClient.Builder = baseClient.newBuilder().dispatcher(Dispatcher())

private val baseClient by lazy {
    OkHttpClient.Builder().addInterceptor(DirectFallback.shared).addNetworkInterceptor(PrivateCleartextOnly).build()
}

/** Plain HTTP only to loopback and private-network hosts. A network interceptor, so it also sees redirects. */
object PrivateCleartextOnly : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        if (!url.isHttps && !isPrivateLanHost(url.host)) throw IOException("Plain HTTP is allowed only to home-network addresses, not ${url.host}")
        return chain.proceed(chain.request())
    }
}
