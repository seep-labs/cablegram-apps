package app.cablegram.telegram

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

// Shared by apps/android-phone and apps/android-tv (spec 004). Keep both copies identical.

/**
 * Random-access reads of Telegram files for a local HTTP Range server (spec 004 FR-007).
 *
 * TDLib, left alone, downloads a whole file as fast as it can: on a Chromecast that filled the
 * storage and froze playback (spike, 2026-09-29). So only a window ahead of the reader is
 * requested, it moves with the reader, and once more than [maxStored] bytes of a file are on disk
 * the local copy is dropped and the window restarts at the reader's position. What was ready just ahead of the reader
 * (up to [keepAhead]) stays in memory over that, so the player has something to play until the download runs again.
 */
class TelegramFileReader(
    private val api: TelegramApi,
    private val window: Long = 48L * MB,
    private val refillAt: Long = 16L * MB,
    private val maxStored: Long = 256L * MB,
    private val keepAhead: Long = 8L * MB,
    private val timeoutMs: Long = 60_000,
    private val stallMs: Long = 10_000,
    /** Why a stream waited or gave up. Error codes only: TDLib's texts can quote a file path with the film's title. */
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Kept(val start: Long, val bytes: ByteArray) {
        val end: Long get() = start + bytes.size
    }

    private val windowStart = ConcurrentHashMap<Int, Long>()
    private val kept = ConcurrentHashMap<Int, Kept>()
    val bytesServed = AtomicLong(0)
    private val newestStream = ConcurrentHashMap<Int, Long>()
    private val streams = AtomicLong(0)
    private val newestRead = ConcurrentHashMap<Int, Long>()
    private val reads = AtomicLong(0)

    /**
     * A new stream of [fileId]. TDLib downloads one window per file, so two readers at different places keep cancelling
     * each other's download and neither gets data: after a seek, the player's old connection did that for a minute. So
     * the newest stream owns the window, and older ones stop reading.
     */
    fun openStream(fileId: Int): Long = streams.incrementAndGet().also { newestStream[fileId] = it }

    fun isNewestStream(fileId: Int, stream: Long): Boolean = newestStream[fileId] == stream

    /**
     * Up to [want] bytes of [fileId] at [position], waiting for Telegram to deliver them.
     * Returns null if nothing arrives within the timeout, or as soon as a newer stream replaces [stream].
     *
     * A download can stop without an error reaching this reader, and nothing restarts it. So when nothing about the file
     * changes for [stallMs], the window is requested again from [position]; waiting alone ended the film.
     */
    suspend fun read(fileId: Int, position: Long, want: Int, stream: Long? = null): ByteArray? {
        val deadline = clock() + timeoutMs
        // Only the newest read asks again: one left over from a closed connection must not pull the window away.
        val id = reads.incrementAndGet().also { newestRead[fileId] = it }
        var seen: TgFile? = null
        var seenAt = clock()
        var readError: TgException? = null
        while (clock() < deadline) {
            if (stream != null && !isNewestStream(fileId, stream)) return null
            keptAt(fileId, position, want)?.let { return it }
            if (!ensureWindow(fileId, position)) {
                delay(REQUEST_RETRY_MS)
                continue
            }
            // Moving the window may just have kept these bytes.
            keptAt(fileId, position, want)?.let { return it }
            val file = api.file(fileId)
            val available = availableAt(file, position)
            if (file != seen) {
                seen = file
                seenAt = clock()
            } else if (clock() - seenAt >= stallMs && newestRead[fileId] == id) {
                log("Telegram file $fileId stalled at $position, asking again: ${describe(file)}${readError?.let { ", read failed: error ${it.code}" }.orEmpty()}")
                // Bytes TDLib reports but cannot read are of no use: start over without them.
                restart(fileId, position, drop = available > 0)
                readError = null
                seen = null
                seenAt = clock()
                continue
            }
            if (available > 0) {
                val count = minOf(want.toLong(), available)
                val bytes = try {
                    api.readPart(fileId, position, count)
                } catch (e: TgException) {
                    // The window can move between the check and the read; look again shortly.
                    readError = e
                    delay(RETRY_MS)
                    continue
                }
                if (bytes.isNotEmpty()) {
                    bytesServed.addAndGet(bytes.size.toLong())
                    return bytes
                }
            }
            withTimeoutOrNull(WAIT_MS) { api.fileUpdates.first { it.id == fileId } }
        }
        log("Telegram file $fileId gave nothing at $position for ${timeoutMs / 1000}s: ${seen?.let(::describe) ?: "connection ${api.connection}"}")
        return null
    }

    /** Drops what is stored for [fileId] (playback stopped). */
    suspend fun release(fileId: Int) {
        windowStart.remove(fileId)
        kept.remove(fileId)
        newestStream.remove(fileId)
        // newestRead stays: a read still waiting for this file must be able to ask again.
        runCatching { api.cancelDownload(fileId) }
        runCatching { api.deleteLocalFile(fileId) }
    }

    /** False when Telegram refused the request; the next call asks again. */
    private suspend fun ensureWindow(fileId: Int, position: Long): Boolean {
        val start = windowStart[fileId]
        if (!needsMove(start, position)) return true
        val file = api.file(fileId)
        if (file.downloadedSize > maxStored) {
            log("Telegram file $fileId: dropping the ${file.downloadedSize / MB} MB stored, continuing at $position")
            val ahead = readAhead(file, position)
            runCatching { api.cancelDownload(fileId) }
            runCatching { api.deleteLocalFile(fileId) }
            if (ahead != null) {
                kept[fileId] = ahead
                if (ahead.end < file.size) return request(fileId, ahead.end)
                windowStart[fileId] = ahead.end
                return true
            }
        }
        kept.remove(fileId)
        return request(fileId, position)
    }

    /** The bytes of [file] ready at [position], at most [keepAhead]; null when there are none or they can't be read. */
    private suspend fun readAhead(file: TgFile, position: Long): Kept? {
        val count = minOf(availableAt(file, position), keepAhead)
        if (count <= 0) return null
        val bytes = try {
            api.readPart(file.id, position, count)
        } catch (_: TgException) {
            return null
        }
        return bytes.takeIf { it.isNotEmpty() }?.let { Kept(position, it) }
    }

    /** Bytes at [position] from what was kept in memory; frees them once the reader is past them. */
    private fun keptAt(fileId: Int, position: Long, want: Int): ByteArray? {
        val ahead = kept[fileId] ?: return null
        if (position >= ahead.end) kept.remove(fileId, ahead)
        if (position !in ahead.start until ahead.end) return null
        val from = (position - ahead.start).toInt()
        return ahead.bytes.copyOfRange(from, minOf(from.toLong() + want, ahead.bytes.size.toLong()).toInt())
            .also { bytesServed.addAndGet(it.size.toLong()) }
    }

    /** Cancelled first, so that TDLib starts afresh even if it still counts the old download as running. */
    private suspend fun restart(fileId: Int, position: Long, drop: Boolean) {
        runCatching { api.cancelDownload(fileId) }
        if (drop) runCatching { api.deleteLocalFile(fileId) }
        request(fileId, position)
    }

    private suspend fun request(fileId: Int, position: Long): Boolean {
        windowStart[fileId] = position
        return try {
            api.download(fileId, position, window)
            true
        } catch (e: TgException) {
            // Forget the window, or the next read would wait for a download that never started.
            windowStart.remove(fileId, position)
            log("Telegram refused file $fileId at $position: error ${e.code}, connection ${api.connection}")
            false
        }
    }

    private fun describe(file: TgFile): String =
        "downloading ${file.downloading}, window ${windowStart[file.id]}, offset ${file.downloadOffset}, " +
            "ready ${file.downloadedPrefixSize}, stored ${file.downloadedSize}, connection ${api.connection}"

    internal fun needsMove(start: Long?, position: Long): Boolean =
        start == null || position < start || position > start + window - refillAt

    companion object {
        const val MB = 1024L * 1024
        private const val WAIT_MS = 500L
        private const val RETRY_MS = 250L
        private const val REQUEST_RETRY_MS = 2_000L

        /** Bytes readable at [position] from what TDLib has contiguously downloaded. */
        fun availableAt(file: TgFile, position: Long): Long {
            val start = file.downloadOffset
            val end = start + file.downloadedPrefixSize
            return if (position in start until end) end - position else 0
        }
    }
}

/** A parsed HTTP `Range` header against a file of [size] bytes. */
sealed interface ByteRange {
    data class Full(val size: Long) : ByteRange
    data class Partial(val start: Long, val end: Long, val size: Long) : ByteRange {
        val length: Long get() = end - start + 1
        val contentRange: String get() = "bytes $start-$end/$size"
    }
    data class Unsatisfiable(val size: Long) : ByteRange {
        val contentRange: String get() = "bytes */$size"
    }

    companion object {
        /** Single ranges only (what players send); anything malformed is served as the full file. */
        fun parse(header: String?, size: Long): ByteRange {
            if (header == null || !header.startsWith("bytes=") || size <= 0) return Full(size)
            val spec = header.removePrefix("bytes=").substringBefore(',').trim()
            val first = spec.substringBefore('-').trim().toLongOrNull()
            val last = spec.substringAfter('-', "").trim().toLongOrNull()
            return when {
                first != null && first >= size -> Unsatisfiable(size)
                first != null -> Partial(first, minOf(last ?: (size - 1), size - 1), size).takeIf { it.start <= it.end } ?: Unsatisfiable(size)
                last != null && last > 0 -> Partial(maxOf(0, size - last), size - 1, size)
                else -> Full(size)
            }
        }
    }
}
