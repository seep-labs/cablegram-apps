package app.cablegram.phone

import android.content.Context
import android.os.Build
import app.cablegram.telegram.TdlibTelegramApi
import app.cablegram.telegram.TelegramDatabaseKey
import app.cablegram.telegram.TelegramRole
import app.cablegram.telegram.TelegramSession
import app.cablegram.telegram.TelegramState
import app.cablegram.telegram.TgParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The phone's one Telegram session (spec 004 US1), shared by the Import screen and the background
 * service that approves TV logins. TDLib runs one client per process, so it lives here, not in a
 * ViewModel. It starts only when the user connects Telegram or this phone linked it before, so
 * people who never use Telegram never load it.
 */
object PhoneTelegram {
    /**
     * Fires when the phone's scan of the library channel changed what the household sees (videos registered,
     * or titles of another channel marked unavailable). The view model listens and refreshes the library, so
     * titles of a previous Telegram account do not linger after connecting a different one.
     */
    val libraryScanned = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * A TV that is waiting for Telegram while this phone has no session of its own to approve it with (null otherwise): the owner is
     * asked to connect Telegram here. Set by [TelegramTvApprovalWatcher], shown by the library as a card.
     */
    val connectNeededFor = kotlinx.coroutines.flow.MutableStateFlow<PendingTvLogin?>(null)

    /** How this phone appears in Telegram → Settings → Devices. */
    val deviceModel: String get() = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    /** Telegram identity is loaded only after Cablegram sign-in. */
    val configured: Boolean get() = true

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var current: TelegramSession? = null

    /** The signed-out client releasing TDLib's database; a new one waits for it (see [session]). */
    @Volatile private var closing: kotlinx.coroutines.Job? = null

    /**
     * The session, creating (and starting) it on first use or after a sign-out closed the old one. A session ended
     * from elsewhere (Telegram → Devices) is still logging out and holds TDLib's database for a moment; the new one
     * waits for it, or TDLib refuses with "Can't lock file td.binlog" (CAB-73).
     */
    fun session(context: Context): TelegramSession = synchronized(this) {
        val old = current
        if (old != null && old.state.value != TelegramState.SignedOut) return old.also { it.retryStartup() }
        if (old != null) {
            val previous = closing
            closing = scope.launch {
                previous?.join()
                old.api.close()
            }
        }
        create(context.applicationContext).also { current = it }
    }

    /** The running session if there is one; never starts TDLib. */
    fun existing(): TelegramSession? = current

    fun wasLinked(context: Context): Boolean = prefs(context).getBoolean(PREF_LINKED, false)

    fun setLinked(context: Context, linked: Boolean) {
        prefs(context).edit().putBoolean(PREF_LINKED, linked).apply()
    }

    /** Choice completion belongs to this Telegram account, never to another account on the phone. */
    fun communityChannelsCompleted(context: Context, userId: Long): Boolean =
        prefs(context).getBoolean("community_channels_v1_$userId", false)

    fun completeCommunityChannels(context: Context, userId: Long) {
        prefs(context).edit().putBoolean("community_channels_v1_$userId", true).apply()
    }

    fun libraryBotsCompleted(context: Context, userId: Long, chatId: Long): Boolean =
        prefs(context).getBoolean("library_bots_v1_${userId}_$chatId", false)

    fun completeLibraryBots(context: Context, userId: Long, chatId: Long) {
        prefs(context).edit().putBoolean("library_bots_v1_${userId}_$chatId", true).apply()
    }

    fun handledLibraryBots(context: Context, userId: Long, chatId: Long): Set<Long> =
        prefs(context).getStringSet("library_bot_decisions_v1_${userId}_$chatId", emptySet()).orEmpty().mapNotNull { it.toLongOrNull() }.toSet()

    fun recordLibraryBotDecision(context: Context, userId: Long, chatId: Long, botId: Long) {
        val ids = handledLibraryBots(context, userId, chatId) + botId
        prefs(context).edit().putStringSet("library_bot_decisions_v1_${userId}_$chatId", ids.map { it.toString() }.toSet()).apply()
    }

    /**
     * The newest connection wins: this phone's Telegram session is another account than the one the Cablegram account
     * now uses (the phone switched Cablegram accounts, or another phone connected a different Telegram). Logs it out
     * of Telegram, so it leaves the person's Devices list, deletes it here, and keeps a notice for the app to show.
     */
    suspend fun signOutStale(context: Context, oldName: String, expectedName: String?) {
        existing()?.let { session -> withTimeoutOrNull(10_000) { runCatching { session.api.logOut() } } }
        forget(context)
        prefs(context).edit()
            .putString(PREF_STALE_OLD, oldName)
            .putString(PREF_STALE_EXPECTED, expectedName.orEmpty())
            .apply()
    }

    /** The notice of the last [signOutStale] (old account, expected account or null), once. */
    fun takeStaleNotice(context: Context): Pair<String, String?>? {
        val p = prefs(context)
        val old = p.getString(PREF_STALE_OLD, null) ?: return null
        val expected = p.getString(PREF_STALE_EXPECTED, null)?.takeIf { it.isNotBlank() }
        p.edit().remove(PREF_STALE_OLD).remove(PREF_STALE_EXPECTED).apply()
        return old to expected
    }

    /** After log-out: drop the session and delete its database, pieces and key. */
    fun forget(context: Context) = synchronized(this) {
        current = null
        // Spec 008: the discovery choice, counts, switches and thumbnail ledger go with the account.
        // The thumbnails themselves are in the TDLib files directory that TelegramDatabaseKey.wipe() removes.
        // A scan or screen still running holds the live store: stop its permit and retire that store, so it cannot write the data back.
        graph?.third?.let { it.controller.endScan(); it.store.retire() }
        graph = null
        app.cablegram.discovery.DiscoveryStore(app.cablegram.discovery.KeystoreDiscoveryStorage(context.applicationContext)).clear()
        setLinked(context, false)
        TelegramDatabaseKey(context.applicationContext).wipe()
        // Auto-add rules went with the store above: stop the background job too (spec 008 FR-013).
        PhoneAutoAdd.rulesChanged(context)
    }

    /** Phone-only video discovery (spec 008) on the same TDLib client as [session]; null until the session exists. */
    @Volatile var discoveryTransport: app.cablegram.discovery.DiscoveryTransport? = null
        private set

    /** Library chat id, the transport (so a new client never reuses the old one's graph) and the graph. */
    @Volatile private var graph: Triple<Long, app.cablegram.discovery.DiscoveryTransport, app.cablegram.discovery.DiscoveryGraph>? = null

    /** Video discovery for this library channel (spec 008); null until the Telegram session exists. */
    fun discovery(context: Context, libraryChatId: Long): app.cablegram.discovery.DiscoveryGraph? = synchronized(this) {
        val transport = discoveryTransport ?: return null
        graph?.takeIf { it.first == libraryChatId && it.second === transport }?.let { return it.third }
        graph?.let { it.third.controller.endScan() }
        app.cablegram.discovery.DiscoveryGraph.create(
            transport, app.cablegram.discovery.KeystoreDiscoveryStorage(context.applicationContext), libraryChatId,
        ).also { graph = Triple(libraryChatId, transport, it) }
    }

    /** The discovery graph if one was built in this process; never starts TDLib. */
    fun existingDiscovery(): app.cablegram.discovery.DiscoveryGraph? = graph?.third

    private fun create(context: Context): TelegramSession {
        val keys = TelegramDatabaseKey(context)
        val client = dev.g000sha256.tdl.TdlClient.create()
        discoveryTransport = app.cablegram.discovery.TdlibDiscoveryTransport(client)
        return TelegramSession(
            api = TdlibTelegramApi(client),
            role = TelegramRole.Phone,
            parameters = {
                closing?.join()
                val store = PairingStore(context)
                val token = store.accountToken ?: throw app.cablegram.telegram.TelegramClientUnavailable()
                val credentials = CatalogClient(store.apiBaseUrl, store).telegramClientCredentials(token)
                TgParameters(
                    databaseDirectory = keys.databaseDirectory.path,
                    filesDirectory = keys.filesDirectory.path,
                    databaseKey = keys.databaseKey(),
                    apiId = credentials.apiId,
                    apiHash = credentials.apiHash,
                    deviceModel = deviceModel,
                    systemVersion = "Android ${Build.VERSION.RELEASE}",
                    applicationVersion = "Cablegram ${BuildConfig.VERSION_NAME}",
                )
            },
            scope = scope,
        ).also { it.start() }
    }

    /** The Cablegram logo as a file TDLib can upload (channel photo); copied from assets once. */
    fun logoPath(context: Context): String? = runCatching {
        val file = java.io.File(context.filesDir, "cablegram_library_photo.jpg")
        if (!file.exists()) {
            context.assets.open("telegram/cablegram_library_photo.jpg").use { input -> file.outputStream().use(input::copyTo) }
        }
        file.path
    }.getOrNull()

    /** Opens a private channel in the Telegram app; Telegram's private links drop the -100 prefix. */
    fun channelLink(chatId: Long): String = "tg://privatepost?channel=${chatId.toString().removePrefix("-100")}&post=1"

    /** A member-only channel link, not an invitation granting access. */
    fun channelWebLink(chatId: Long): String = "https://t.me/c/${chatId.toString().removePrefix("-100")}/1"

    /**
     * "Approve my TVs automatically" (spec 004 US2): off by default, so a notification asks first. The
     * login link comes from the server, and approving it gives that link's holder a session on the
     * user's Telegram account; the user should see and confirm it unless they opted in.
     */
    fun autoApproveTvs(context: Context): Boolean = prefs(context).getBoolean(PREF_AUTO_APPROVE, false)

    fun setAutoApproveTvs(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_AUTO_APPROVE, enabled).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences("cablegram_telegram_link", Context.MODE_PRIVATE)
    private const val PREF_LINKED = "linked"
    private const val PREF_STALE_OLD = "stale_signed_out_name"
    private const val PREF_STALE_EXPECTED = "stale_expected_name"
    private const val PREF_AUTO_APPROVE = "auto_approve_tvs"
}
