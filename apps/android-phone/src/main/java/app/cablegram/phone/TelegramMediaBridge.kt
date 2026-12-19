package app.cablegram.phone

import android.content.Context
import app.cablegram.telegram.TelegramFileReader
import app.cablegram.telegram.TelegramSession
import app.cablegram.telegram.TelegramState
import app.cablegram.telegram.TgConnection
import app.cablegram.phone.diagnostics.StreamProblemStage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/** A Telegram video the phone can stream to a TV that holds no Telegram session itself. */
data class TelegramFileRef(val fileId: Int, val size: Long, val mime: String)

/**
 * The phone could not check a Telegram video just now: the control plane or Telegram didn't answer, or the session was
 * still starting. Not the same as "not in the library channel": the TV should try again, not tell the viewer it's gone
 * (#252).
 */
class TelegramLookupUnavailable(message: String, cause: Throwable? = null) : Exception(message, cause)

/** What [LanLibraryServer] needs to serve `/telegram/<file id>` (spec 004 US8). Blocking: the server is threaded. */
interface TelegramMedia {
    /**
     * True when this phone has no usable Telegram session: never linked here, signed out, or waiting for the user
     * (number, code, password). False while the session is still starting; [resolve] waits for that. Never blocks.
     */
    val signedOut: Boolean get() = false
    /**
     * Resolves Telegram's unique file id (the part after `tgfile:`) to a readable file, or null when it isn't in the
     * library channel (or was removed). Throws [TelegramLookupUnavailable] when that could not be checked.
     */
    fun resolve(uniqueId: String): TelegramFileRef?
    /** Up to [want] bytes at [position], or null if Telegram delivered nothing in time. */
    fun read(fileId: Int, position: Long, want: Int): ByteArray?
    /** Nothing more will be read from [fileId] for now: stop its download and drop what is stored. */
    fun release(fileId: Int) {}
}

/**
 * Serves Telegram titles from this phone's own session, for temporary TVs that must not hold one.
 * Only the household's library channel is read (FR-005). The window reader keeps at most a small part
 * of the file on the phone, and it is dropped a minute after the last request.
 */
class PhoneTelegramMedia(
    private val context: Context,
    /**
     * Whether the household hid or deleted this source (`tgfile:<unique id>`). A removed title is never served,
     * even to a TV that still holds a capability for this phone (review fix 6).
     */
    private val isRemoved: suspend (stableSourceKey: String) -> Boolean,
    /** How far ahead Telegram downloads per request; streaming to a TV wants a large window, analysis a small one. */
    private val window: Long = 48L * TelegramFileReader.MB,
    private val refillAt: Long = 16L * TelegramFileReader.MB,
    private val sessionProvider: () -> TelegramSession = { PhoneTelegram.session(context) },
    private val wasLinked: () -> Boolean = { PhoneTelegram.wasLinked(context) },
    /** How long a TV's request waits for a session that is still starting (a phone woken by the request). */
    private val readyWaitMs: Long = 20_000,
    private val chatId: suspend () -> Long?,
    /** A lookup or read failed: reported so we can tell Telegram, the device and Cablegram's server apart (#252). */
    private val onProblem: (StreamProblemStage, TgConnection, Throwable?) -> Unit = { _, _, _ -> },
) : TelegramMedia {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val known = ConcurrentHashMap<String, TelegramFileRef>()
    private val reader by lazy { TelegramFileReader(sessionProvider().api, window = window, refillAt = refillAt) }
    /** Last read per file: several TVs can stream different titles at once (review fix 7). */
    private val lastUsed = ConcurrentHashMap<Int, Long>()
    @Volatile private var releaseJobRunning = false

    override val signedOut: Boolean
        get() = !wasLinked() || sessionProvider().state.value.let { it !is TelegramState.Starting && it !is TelegramState.Ready }

    override fun resolve(uniqueId: String): TelegramFileRef? = runBlocking {
        if (!wasLinked()) return@runBlocking null
        val session = sessionProvider()
        val removed = try {
            isRemoved("tgfile:$uniqueId")
        } catch (error: TelegramLookupUnavailable) {
            problem(StreamProblemStage.RemovedList, error)
            throw error
        }
        if (removed) return@runBlocking null
        val settled = withTimeoutOrNull(readyWaitMs) { session.state.first { it !is TelegramState.Starting } }
            ?: throw TelegramLookupUnavailable("Telegram session still starting").also { problem(StreamProblemStage.SessionStart, it) }
        // Any other state is a sign-in the user has to do: the server sees [signedOut] and says so.
        if (settled !is TelegramState.Ready) return@runBlocking null
        known[uniqueId]?.let { return@runBlocking it }
        val channel = chatId()
            ?: throw TelegramLookupUnavailable("library channel unknown").also { problem(StreamProblemStage.ChannelId, it) }
        try {
            app.cablegram.telegram.TelegramLibrarySync.forEachVideo(session.api, channel) { video ->
                known[video.file.uniqueId] = TelegramFileRef(video.file.id, video.file.size, video.mimeType.ifBlank { "video/mp4" })
                video.file.uniqueId == uniqueId
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            throw TelegramLookupUnavailable("library channel unreadable", error).also { problem(StreamProblemStage.ChannelRead, error) }
        }
        known[uniqueId]
    }

    override fun read(fileId: Int, position: Long, want: Int): ByteArray? = runBlocking {
        touch(fileId)
        reader.read(fileId, position, want).also { if (it == null) problem(StreamProblemStage.FileRead, null) }
    }

    private fun problem(stage: StreamProblemStage, error: Throwable?) {
        runCatching { onProblem(stage, sessionProvider().api.connection, error) }
    }

    override fun release(fileId: Int) {
        lastUsed.remove(fileId)
        scope.launch { runCatching { reader.release(fileId) } }
    }

    /** Each file's window is dropped a minute after its own last read, not when another file is read. */
    private fun touch(fileId: Int) {
        lastUsed[fileId] = System.currentTimeMillis()
        if (releaseJobRunning) return
        releaseJobRunning = true
        scope.launch {
            while (true) {
                delay(10_000)
                val now = System.currentTimeMillis()
                for ((id, at) in lastUsed) {
                    if (now - at >= IDLE_RELEASE_MS && lastUsed.remove(id, at)) reader.release(id)
                }
                if (lastUsed.isEmpty()) {
                    releaseJobRunning = false
                    // A read that arrived meanwhile saw the job still running; keep going for it.
                    if (lastUsed.isEmpty()) break
                    releaseJobRunning = true
                }
            }
        }
    }

    private companion object {
        const val IDLE_RELEASE_MS = 60_000L
    }
}

/** The bytes `[start, end]` of a Telegram file, read in [CHUNK]-sized pieces (players read ~16 KB at a time). */
class TelegramRangeStream(
    private val read: (position: Long, want: Int) -> ByteArray?,
    private var position: Long,
    private val end: Long,
) : InputStream() {
    private var buffer = ByteArray(0)
    private var offset = 0

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (position > end) return -1
        if (offset >= buffer.size) {
            val want = minOf(end - position + 1, CHUNK).toInt()
            buffer = read(position, want)?.takeIf { it.isNotEmpty() } ?: return -1
            offset = 0
        }
        val n = minOf(len, buffer.size - offset)
        System.arraycopy(buffer, offset, b, off, n)
        offset += n
        position += n
        return n
    }

    companion object {
        const val CHUNK = 1024L * 1024
    }
}

/**
 * The household's hidden and deleted Telegram sources, as the control plane lists them (review fix 6).
 * Refreshed at most once a minute; a failed refresh keeps the last list. Until it has been loaded once, nothing is
 * served: [contains] throws [TelegramLookupUnavailable], so the TV hears "try again" rather than "gone" (#252).
 */
class RemovedTelegramSources(private val client: CatalogClient, private val tokens: AccountTokens) {
    @Volatile private var keys: Set<String>? = null
    @Volatile private var loadedAt = 0L

    suspend fun contains(stableSourceKey: String): Boolean {
        if (keys == null || System.currentTimeMillis() - loadedAt > REFRESH_MS) {
            val token = tokens.accountToken
            val latest = token?.let { client.telegramTombstones(it) }
            if (latest != null) {
                keys = latest.map { it.stableSourceKey }.toSet()
                loadedAt = System.currentTimeMillis()
            }
        }
        val loaded = keys ?: throw TelegramLookupUnavailable("removed sources not loaded")
        return loaded.contains(stableSourceKey)
    }

    private companion object {
        const val REFRESH_MS = 60_000L
    }
}

