package app.cablegram.data

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * #245: the photos of library channel posts that are titles' posters, kept on this TV. [posterUri] answers from disk at
 * once; a photo not there yet is loaded in the background through [load] (the TV's own Telegram), and [onLoaded] asks
 * for the library to be drawn again. A photo that can't be loaded (no Telegram on this TV) is tried again after
 * [retryAfterMs], so the library build never waits for Telegram.
 */
class ChannelPosterCache(
    private val dir: File,
    private val scope: CoroutineScope,
    private val load: suspend (messageId: Long) -> ByteArray?,
    private val onLoaded: (itemId: String, uri: String) -> Unit,
    private val retryAfterMs: Long = 10 * 60_000L,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
) {
    private val loading = ConcurrentHashMap.newKeySet<String>()
    private val failedAt = ConcurrentHashMap<String, Long>()

    fun file(itemId: String, messageId: Long) = File(dir, "${itemId.filter { it.isLetterOrDigit() || it == '-' }}-$messageId.jpg")

    fun posterUri(itemId: String, messageId: Long): String? {
        val file = file(itemId, messageId)
        if (file.exists()) return file.toURI().toString()
        val key = file.name
        val failed = failedAt[key]
        if (failed != null && now() - failed < retryAfterMs) return null
        if (loading.add(key)) scope.launch(io) {
            try {
                val bytes = runCatching { load(messageId) }.getOrNull()
                if (bytes == null || bytes.isEmpty()) {
                    failedAt[key] = now()
                } else {
                    dir.mkdirs()
                    val pending = File(dir, "$key.pending")
                    pending.writeBytes(bytes)
                    if (!pending.renameTo(file)) { pending.copyTo(file, overwrite = true); pending.delete() }
                    failedAt.remove(key)
                    // Older photos of the same title go.
                    val prefix = key.substringBeforeLast('-') + "-"
                    dir.listFiles()?.filter { it.name.startsWith(prefix) && it.name != key }?.forEach { it.delete() }
                    onLoaded(itemId, file.toURI().toString())
                }
            } finally {
                loading.remove(key)
            }
        }
        return null
    }

    fun clear() {
        failedAt.clear()
        dir.deleteRecursively()
    }
}
