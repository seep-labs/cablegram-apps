package app.cablegram.data

import android.content.Context
import android.net.Uri
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Brand clips are downloaded once from media.cablegram.app and played from this TV's storage after that, so a play
 * never waits on the network for decoration. The first appearance of a clip streams it and keeps a copy. The copies
 * are capped at [MAX_TOTAL_BYTES]; the least recently shown go first.
 */
object SignatureClips {
    /** Off on servers that are not Cablegram's own: brand clips come from media.cablegram.app. */
    @Volatile var enabled = true
    private const val MAX_TOTAL_BYTES = 80L * 1024 * 1024
    private const val MAX_CLIP_BYTES = 20L * 1024 * 1024
    @Volatile private var directory: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloading: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val client by lazy {
        app.cablegram.data.cablegramHttpClient().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(3, TimeUnit.MINUTES).build()
    }

    fun init(context: Context) {
        if (directory != null) return
        init(File(context.applicationContext.filesDir, "signature-clips"), prefetch = true)
    }

    internal fun init(dir: File, prefetch: Boolean) {
        dir.mkdirs()
        directory = dir
        if (prefetch) scope.launch {
            if (!enabled) return@launch
            // Enough for the usual journeys: up to two waiting clips, two opening clips to vary between, and the
            // password clip. Error animations are bundled in the app.
            fun missing(urls: List<String>) = urls.filterNot(::isCached).shuffled()
                .take((2 - urls.count(::isCached)).coerceAtLeast(0))
            (missing(DEFAULT_LOADING_VIDEOS) + missing(OPENING_VIDEOS) + TELEGRAM_PASSWORD_VIDEO_URL).forEach(::fetch)
        }
    }

    internal fun fileFor(url: String): File? = directory?.let { dir ->
        val hash = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        File(dir, "${hash.take(32)}.mp4")
    }

    fun isCached(url: String): Boolean = fileFor(url)?.let { it.isFile && it.length() > 0 } == true

    /** The stored copy when there is one; otherwise the network address, and a copy is kept for next time. */
    fun playable(url: String): String {
        val file = fileFor(url) ?: return url
        if (file.isFile && file.length() > 0) {
            file.setLastModified(System.currentTimeMillis())
            return Uri.fromFile(file).toString()
        }
        scope.launch { fetch(url) }
        return url
    }

    /** The same clip at the bucket's r2.dev address, used only when [SIGNATURE_CLIP_BASE] can't be reached. */
    fun fallbackFor(url: String): String? =
        url.takeIf { it.startsWith("$SIGNATURE_CLIP_BASE/") }?.replaceFirst(SIGNATURE_CLIP_BASE, LEGACY_CLIP_BASE)

    /** A random clip, preferring stored ones once there are at least two to vary between. */
    fun pick(urls: List<String>): String {
        val stored = urls.filter(::isCached)
        return (if (stored.size >= 2) stored else urls).random()
    }

    private fun fetch(url: String) {
        if (!enabled) return
        if (!download(url, url)) fallbackFor(url)?.let { download(url, it) }
    }

    /** Stores the clip named [url], read from [from]; true when it is stored. */
    private fun download(url: String, from: String): Boolean {
        val target = fileFor(url) ?: return false
        if (isCached(url)) return true
        if (!downloading.add(url)) return false
        val part = File(target.path + ".part")
        try {
            client.newCall(Request.Builder().url(from).build()).execute().use { response ->
                val body = response.body
                if (!response.isSuccessful || body == null || body.contentLength() > MAX_CLIP_BYTES) return false
                var written = 0L
                body.byteStream().use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            written += read
                            if (written > MAX_CLIP_BYTES) return false
                            output.write(buffer, 0, read)
                        }
                    }
                }
            }
            if (part.length() > 0 && part.renameTo(target)) { trim(); return true }
            return false
        } catch (_: Exception) {
            // Decoration only: the clip streams again next time.
            return false
        } finally {
            part.delete()
            downloading.remove(url)
        }
    }

    private fun trim() {
        val clips = directory?.listFiles { file -> file.name.endsWith(".mp4") }?.sortedByDescending { it.lastModified() } ?: return
        var total = 0L
        clips.forEach { clip -> total += clip.length(); if (total > MAX_TOTAL_BYTES) clip.delete() }
    }
}
