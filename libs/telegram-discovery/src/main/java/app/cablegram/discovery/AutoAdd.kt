package app.cablegram.discovery

import app.cablegram.telegram.TgException
import kotlinx.coroutines.sync.Mutex

/** What one auto-add run did over all chats with Auto-add on (FR-013). Counts only: no chat id, title or message. */
data class AutoAddSummary(val chats: Int, val added: Int, val failed: Int, val skipped: AutoAddSkip? = null)

enum class AutoAddSkip {
    /** Another run is going on (the app and the background job share one lock). */
    Busy,
    NothingOn,
    NoLibrary,
    /** The titles already in the library, or hidden or deleted, couldn't be fetched; forwarding could re-add one (FR-012). */
    LibraryListUnavailable,
}

/**
 * Auto-add (spec 008 FR-013). Reads each chat only back to the newest message the last run saw, at most
 * [READ_CAP] videos and [READ_CAP] files, with the same search calls as the picker; never a whole history.
 * Forwards only into the library channel, oldest first, through the shared throttle (FR-007).
 */
internal class AutoAddRunner(
    private val transport: DiscoveryTransport,
    private val gate: DiscoveryGate,
    private val throttle: RequestThrottle,
    private val libraryChatId: () -> Long?,
    private val store: DiscoveryStore,
    private val now: () -> Long,
) {
    private val running = Mutex()

    suspend fun catchUp(knownUniqueIds: suspend () -> Set<String>?): AutoAddSummary {
        if (!running.tryLock()) return AutoAddSummary(0, 0, 0, AutoAddSkip.Busy)
        try {
            val chosen = store.choice()
            val rules = store.autoAddRules().filter { it.chatId in chosen }
            if (rules.isEmpty()) return AutoAddSummary(0, 0, 0, AutoAddSkip.NothingOn)
            val library = libraryChatId() ?: return AutoAddSummary(rules.size, 0, 0, AutoAddSkip.NoLibrary)
            val known = knownUniqueIds()?.toMutableSet() ?: return AutoAddSummary(rules.size, 0, 0, AutoAddSkip.LibraryListUnavailable)
            var added = 0
            var failed = 0
            for (rule in rules) {
                // Turned off or unticked while an earlier chat ran: leave it alone.
                if (store.autoAddRule(rule.chatId) == null || rule.chatId !in store.choice()) continue
                val run = runChat(rule, library, known)
                added += run.added
                failed += run.failed
            }
            return AutoAddSummary(rules.size, added, failed)
        } finally {
            running.unlock()
        }
    }

    private suspend fun runChat(rule: AutoAddRule, library: Long, known: MutableSet<String>): AutoAddRun {
        gate.requireChosen(rule.chatId)
        // Up to which message this run is finished; saved only after the forwards for it are done.
        var done = rule.lastSeenMessageId
        var added = 0
        var failed = 0
        try {
            val chat = throttle.run { transport.chat(rule.chatId) }
            val problem = when {
                chat == null || !chat.isMember -> AutoAddProblem.NotMember
                chat.protectedContent -> AutoAddProblem.ProtectedChat
                else -> null
            }
            if (problem != null) return record(rule, done, false, AutoAddRun(now(), 0, 0, problem))

            val fresh = ArrayList<TransportVideo>()
            var newest = rule.lastSeenMessageId
            for (files in listOf(false, true)) {
                var from = 0L
                var read = 0
                while (read < READ_CAP) {
                    val page = throttle.run { transport.search(rule.chatId, files, from, minOf(PAGE, READ_CAP - read)) }
                    if (page.videos.isEmpty()) break
                    read += page.videos.size
                    var reachedLastRun = false
                    for (v in page.videos) {
                        newest = maxOf(newest, v.messageId)
                        if (v.messageId <= rule.lastSeenMessageId) reachedLastRun = true
                        else if (v.isLongEnough(files, rule.minSeconds) && (rule.maxBytes <= 0 || v.sizeBytes <= rule.maxBytes)) fresh += v
                    }
                    if (reachedLastRun || page.nextFromMessageId == from) break
                    from = page.nextFromMessageId
                }
            }

            // Unsaveable messages can't be forwarded; files already in the library (or hidden/deleted) are skipped.
            // The same file posted twice: the first post (the oldest) is the one added.
            val candidates = fresh.sortedBy { it.messageId }.filter { it.canBeSaved && it.uniqueId !in known }.distinctBy { it.uniqueId }
            val chosen = if (!rule.started) candidates.sortedByDescending { it.messageId }.take(FIRST_RUN_VIDEOS) else candidates
            for (batch in chosen.sortedBy { it.messageId }.chunked(FORWARD_BATCH)) {
                val byMessage = batch.associateBy { it.messageId }
                val results = throttle.run { transport.forward(library, rule.chatId, batch.map { it.messageId }.toLongArray()) }
                for (r in results) when (r) {
                    is ForwardResult.Sent -> { added++; byMessage[r.sourceMessageId]?.let { known += it.uniqueId } }
                    is ForwardResult.Failed -> failed++
                }
                done = maxOf(done, batch.last().messageId)
            }
            // Everything read is finished, so the first-run limit no longer applies (also after an empty first run).
            return record(rule, maxOf(done, newest), true, AutoAddRun(now(), added, failed))
        } catch (e: TgException) {
            // Keep what was forwarded; the next run reads the rest again. Once something was sent, the first run is over.
            return record(rule, done, done > rule.lastSeenMessageId, AutoAddRun(now(), added, failed, AutoAddProblem.TelegramError))
        }
    }

    private fun record(rule: AutoAddRule, lastSeen: Long, started: Boolean, run: AutoAddRun): AutoAddRun {
        store.recordAutoAddRun(rule.chatId, lastSeen, started, run)
        return run
    }

    companion object {
        /** At most this many videos, and this many files, are read per chat and run (the scan's window). */
        const val READ_CAP = 100
        /** Turning auto-add on adds this many of the newest matching videos once (owner decision, 2026-12-06). */
        const val FIRST_RUN_VIDEOS = 10
        private const val PAGE = 50
        private const val FORWARD_BATCH = 100
    }
}
