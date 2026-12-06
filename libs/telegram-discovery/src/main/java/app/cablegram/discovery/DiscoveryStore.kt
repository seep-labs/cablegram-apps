package app.cablegram.discovery

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// Phone only (spec 008). Everything here stays on the phone, encrypted, and is never sent anywhere.

/** Where the encrypted document lives. The phone uses the Keystore; tests use memory. */
interface DiscoveryStorage {
    fun read(): String?
    fun write(json: String)
    fun clear()
}

@Serializable data class StoredChoice(val chatId: Long, val kind: ChatKind, val title: String, val chosenAt: Long)

@Serializable data class StoredScanRow(
    val chatId: Long,
    val kind: ChatKind,
    val title: String,
    val protectedContent: Boolean,
    val videos: Int,
    val files: Int,
    /** When this chat was last read. */
    val scannedAt: Long,
    /** Newest message id of the chat when it was read; a rescan skips the chat while it is unchanged. */
    val lastMessageId: Long = 0,
)

/** Why the last auto-add run of a chat added nothing (shown on the chat). */
@Serializable enum class AutoAddProblem { NotMember, ProtectedChat, TelegramError }

/** The last auto-add run of one chat: counts and a reason, never message data. */
@Serializable data class AutoAddRun(val at: Long, val added: Int, val failed: Int, val problem: AutoAddProblem? = null)

/** Auto-add for one chosen chat (FR-013). */
@Serializable data class AutoAddRule(
    val chatId: Long,
    val minSeconds: Int,
    /** 0 means no limit. */
    val maxBytes: Long = 0,
    /** Newest message a run has finished with; later runs read only newer messages. */
    val lastSeenMessageId: Long = 0,
    /** False until the first run finishes: that run adds only the newest few matching videos. */
    val started: Boolean = false,
    val lastRun: AutoAddRun? = null,
)

@Serializable data class DiscoveryState(
    /** Starts empty: nothing is chosen until the owner ticks it (FR-008). */
    val choice: List<StoredChoice> = emptyList(),
    val scan: List<StoredScanRow> = emptyList(),
    /** Chats already counted by an unfinished scan, so Look again can continue (US1 acceptance 5). */
    val scanned: List<Long> = emptyList(),
    val scanCompleted: Boolean = false,
    val includePersonalChats: Boolean = false,
    val includeSavedMessages: Boolean = false,
    val includeBotChats: Boolean = false,
    /** Videos shorter than this are left out of the scan and the picker; 0 means any length. */
    val minVideoSeconds: Int = DEFAULT_MIN_VIDEO_SECONDS,
    /** TDLib file ids of thumbnails and photos downloaded for a chat, so unticking can delete exactly those. */
    val thumbnails: Map<Long, List<Int>> = emptyMap(),
    /** Chosen chats with Auto-add on (FR-013). Dropped with the chat. */
    val autoAdd: List<AutoAddRule> = emptyList(),
)

class DiscoveryStore(private val storage: DiscoveryStorage) {
    private val json = Json { ignoreUnknownKeys = true }
    private var state: DiscoveryState = load()

    private fun load(): DiscoveryState = runCatching { storage.read()?.let { json.decodeFromString<DiscoveryState>(it) } }.getOrNull() ?: DiscoveryState()

    private var retired = false

    @Synchronized private fun update(change: (DiscoveryState) -> DiscoveryState) {
        if (retired) return
        state = change(state)
        storage.write(json.encodeToString(state))
    }

    @Synchronized fun snapshot(): DiscoveryState = state
    fun choice(): Set<Long> = snapshot().choice.map { it.chatId }.toSet()
    fun switches() = snapshot().let { DiscoverySwitches(it.includePersonalChats, it.includeSavedMessages, it.includeBotChats) }

    fun minVideoSeconds(): Int = snapshot().minVideoSeconds

    /** The counts depend on this length, so a change clears the scan results (the chosen chats stay). */
    fun setMinVideoSeconds(seconds: Int) = update {
        it.copy(minVideoSeconds = seconds, scan = emptyList(), scanned = emptyList(), scanCompleted = false)
    }

    fun setChoice(chosen: List<StoredChoice>) = update { it.copy(choice = chosen) }
    fun setSwitches(switches: DiscoverySwitches) = update {
        it.copy(includePersonalChats = switches.includePersonalChats, includeSavedMessages = switches.includeSavedMessages, includeBotChats = switches.includeBotChats)
    }

    fun addScanRow(row: StoredScanRow) = update {
        it.copy(scan = it.scan.filter { r -> r.chatId != row.chatId } + row, scanned = (it.scanned + row.chatId).distinct())
    }
    fun finishScan(completed: Boolean) = update { it.copy(scanCompleted = completed) }
    fun restartScan() = update { it.copy(scanned = emptyList(), scanCompleted = false) }

    fun recordThumbnail(chatId: Long, fileId: Int) = update {
        it.copy(thumbnails = it.thumbnails + (chatId to ((it.thumbnails[chatId].orEmpty() + fileId).distinct())))
    }
    fun thumbnailsOf(chatId: Long): List<Int> = snapshot().thumbnails[chatId].orEmpty()

    fun autoAddRules(): List<AutoAddRule> = snapshot().autoAdd
    fun autoAddRule(chatId: Long): AutoAddRule? = snapshot().autoAdd.firstOrNull { it.chatId == chatId }

    /** Turns auto-add on or changes its settings; what the last run saw is kept. */
    fun setAutoAdd(chatId: Long, minSeconds: Int, maxBytes: Long) = update { state ->
        val old = state.autoAdd.firstOrNull { it.chatId == chatId }
        val rule = old?.copy(minSeconds = minSeconds, maxBytes = maxBytes) ?: AutoAddRule(chatId, minSeconds, maxBytes)
        state.copy(autoAdd = state.autoAdd.filter { it.chatId != chatId } + rule)
    }

    fun removeAutoAdd(chatId: Long) = update { it.copy(autoAdd = it.autoAdd.filter { r -> r.chatId != chatId }) }

    /** Saves a finished run. Does nothing if auto-add was turned off meanwhile; [lastSeen] never moves backwards. */
    internal fun recordAutoAddRun(chatId: Long, lastSeen: Long, started: Boolean, run: AutoAddRun) = update { state ->
        state.copy(autoAdd = state.autoAdd.map {
            if (it.chatId == chatId) it.copy(lastSeenMessageId = maxOf(it.lastSeenMessageId, lastSeen), started = it.started || started, lastRun = run) else it
        })
    }

    /** Forgets a chat everywhere: choice, scan row, thumbnail ledger and auto-add. The files are deleted by [DiscoveryCleaner]. */
    fun dropChat(chatId: Long) = update {
        it.copy(
            choice = it.choice.filter { c -> c.chatId != chatId },
            scan = it.scan.filter { r -> r.chatId != chatId },
            scanned = it.scanned - chatId,
            thumbnails = it.thumbnails - chatId,
            autoAdd = it.autoAdd.filter { r -> r.chatId != chatId },
        )
    }

    /** After a disconnect: whoever still holds this store can no longer write to the phone's storage. */
    @Synchronized fun retire() { retired = true; state = DiscoveryState() }

    /** Disconnect Telegram: the choice, the switches, the counts and the ledger all go (spec edge cases). */
    fun clear() {
        state = DiscoveryState()
        storage.clear()
    }
}
