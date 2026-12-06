package app.cablegram.phone

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.cablegram.discovery.AutoAddRule
import app.cablegram.discovery.AutoAddSummary
import app.cablegram.discovery.DiscoveryStore
import app.cablegram.discovery.KeystoreDiscoveryStorage
import app.cablegram.telegram.TelegramState
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// Spec 008 FR-013 on the Android phone: *when* auto-add runs. What it reads and forwards is decided in
// libs/telegram-discovery (TelegramDiscovery.autoAddCatchUp); every trigger here calls that same catch-up.

object PhoneAutoAdd {
    private const val WORK = "telegram-auto-add"
    /** A season posted at once becomes one run: wait until the chat has been quiet this long. */
    private const val QUIET_MS = 30_000L
    private const val TG = "tgfile:"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Chats with Auto-add on, kept in memory so the live trigger needn't read the encrypted store per message. */
    private val chats = MutableStateFlow<Set<Long>>(emptySet())

    private val _lastSummary = MutableStateFlow<AutoAddSummary?>(null)
    /** The last finished run, for the screen; null before the first one in this process. */
    val lastSummary = _lastSummary.asStateFlow()

    private fun rules(context: Context): List<AutoAddRule> =
        (PhoneTelegram.existingDiscovery()?.store ?: DiscoveryStore(KeystoreDiscoveryStorage(context.applicationContext))).autoAddRules()

    /** After any change to the rules: the periodic job runs only while a chat has Auto-add on. */
    fun rulesChanged(context: Context) {
        val app = context.applicationContext
        val on = rules(app)
        chats.value = on.map { it.chatId }.toSet()
        val work = WorkManager.getInstance(app)
        if (on.isEmpty()) {
            work.cancelUniqueWork(WORK)
            return
        }
        val request = PeriodicWorkRequestBuilder<AutoAddWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        work.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /**
     * One catch-up now. Null when it couldn't start: Telegram isn't connected on this phone, the phone is signed in
     * to another Telegram account than the household's, or the server can't be reached.
     */
    suspend fun runOnce(context: Context, reason: String): AutoAddSummary? {
        val app = context.applicationContext
        if (rules(app).isEmpty()) { rulesChanged(app); return null }
        if (!PhoneTelegram.wasLinked(app)) return null
        val pairing = PairingStore(app)
        val token = pairing.accountToken ?: return null
        val client = CatalogClient(pairing.apiBaseUrl, pairing)
        val link = client.telegramLink(token)?.takeIf { it.linked } ?: return null
        val libraryChatId = link.chatId ?: return null
        val session = PhoneTelegram.session(app)
        val ready = withTimeoutOrNull(60_000) { session.state.first { it is TelegramState.Ready } } as? TelegramState.Ready ?: return null
        // Another Telegram account on this phone can't post into the household's library channel.
        if (link.userId != null && link.userId != ready.user.id) return null
        val graph = PhoneTelegram.discovery(app, libraryChatId) ?: return null
        val summary = graph.discovery.autoAddCatchUp { knownUniqueIds(app, client, token) }
        // Counts only: no chat id or title may reach a log (FR-002).
        PairLog.i("Auto-add ($reason): ${summary.added} added, ${summary.failed} failed, ${summary.chats} chat(s)" + (summary.skipped?.let { ", skipped: $it" } ?: ""))
        if (summary.added > 0) {
            // The library watcher runs only while TVs are paired and the app was used lately: register the new titles here.
            try { TelegramTvApprovalWatcher.phoneLibrarySync(pairing, client, session.api, libraryChatId).fullScan() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { PairLog.e("Auto-add: library scan failed", e) }
        }
        _lastSummary.value = summary
        return summary
    }

    /**
     * Remote unique ids of titles in the library and of hidden or deleted ones (FR-012). Null when the hidden and
     * deleted list can't be fetched: then nothing is forwarded, so a deleted title can't come back.
     */
    private suspend fun knownUniqueIds(context: Context, client: CatalogClient, token: String): Set<String>? {
        val tombstones = client.telegramTombstones(token) ?: return null
        return (LibraryStore(context).list().mapNotNull { it.telegramFileKey } + tombstones.map { it.stableSourceKey })
            .filter { it.startsWith(TG) }.map { it.removePrefix(TG) }.toSet()
    }

    /** While the app is in front: a catch-up when it opens, and one after new posts in an auto-add chat go quiet. */
    @OptIn(FlowPreview::class)
    fun startLive(app: PhoneApplication) {
        chats.value = rules(app).map { it.chatId }.toSet()
        scope.launch {
            app.foreground.collectLatest { front ->
                if (!front || chats.value.isEmpty()) return@collectLatest
                quietly { runOnce(app, "app opened") }
                val session = PhoneTelegram.existing() ?: return@collectLatest
                session.api.newMessages
                    .filter { it.chatId in chats.value }
                    .debounce(QUIET_MS)
                    .collect { quietly { runOnce(app, "new post") } }
            }
        }
    }

    private suspend fun quietly(block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { PairLog.e("Auto-add failed", e) }
    }
}

/** The periodic background run (about every 15 minutes, longer in Doze). Always succeeds: the next period retries. */
class AutoAddWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        try { PhoneAutoAdd.runOnce(applicationContext, "background") }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { PairLog.e("Auto-add (background) failed", e) }
        return Result.success()
    }
}
