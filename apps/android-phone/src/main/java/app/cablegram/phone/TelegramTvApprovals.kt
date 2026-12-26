package app.cablegram.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import app.cablegram.telegram.TelegramLibrarySync
import app.cablegram.telegram.TelegramState
import app.cablegram.telegram.TgException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Signs paired TVs in to the household's Telegram with this phone's session (spec 004 US2, FR-003):
 * a TV posts its login link, the phone approves it like Telegram's "Scan QR" would.
 *
 * Runs inside [LanLibraryService] only on the phone that linked Telegram. A TV's link lives about
 * 30 s before TDLib replaces it, so this polls every 5 s, and faster while a TV is signing in (a push over the relay
 * socket would be cheaper; see spec 004 tasks).
 */
class TelegramTvApprovalWatcher(private val context: Context, private val scope: CoroutineScope) {
    private val store = PairingStore(context)
    // Read per call so switching servers takes effect without restarting the service.
    private val client get() = CatalogClient(store.apiBaseUrl, store)
    private var job: Job? = null

    fun start() {
        if (job?.isActive == true || !PhoneTelegram.configured) return
        startLibrarySync()
        startTrustWork()
        job = scope.launch {
            val asked = mutableSetOf<String>()
            val askedPassword = mutableSetOf<String>()
            var twoStepReportedAt = 0L
            var activeAt = 0L
            var householdLinked = false
            var linkCheckedAt = 0L
            while (isActive) {
                val token = store.accountToken
                if (!token.isNullOrBlank() && !PhoneTelegram.wasLinked(context)) {
                    // No Telegram session here: a TV waiting for Telegram can only be told to connect it on this phone.
                    val now = System.currentTimeMillis()
                    if (now - linkCheckedAt > LINK_CHECK_MS) {
                        householdLinked = client.telegramLink(token)?.linked == true
                        linkCheckedAt = now
                    }
                    val waiting = if (householdLinked) client.pendingTvLogins(token).orEmpty().firstOrNull() else null
                    if (waiting != null) {
                        activeAt = now
                        if (PhoneTelegram.connectNeededFor.value?.requestId != waiting.requestId) {
                            PhoneTelegram.connectNeededFor.value = waiting
                            TelegramConnectNeeded.ask(context, waiting)
                        }
                    } else if (PhoneTelegram.connectNeededFor.value != null) {
                        PhoneTelegram.connectNeededFor.value = null
                        TelegramConnectNeeded.cancel(context)
                    }
                } else if (PhoneTelegram.connectNeededFor.value != null) {
                    PhoneTelegram.connectNeededFor.value = null
                    TelegramConnectNeeded.cancel(context)
                }
                if (!token.isNullOrBlank() && PhoneTelegram.wasLinked(context)) {
                    // First, and never behind an approval that waits for this phone's session: a TV that wants the
                    // password shows its prompt until the phone screen opens (CAB-73).
                    val passwords = client.pendingTvPasswordRequests(token)
                    passwords?.forEach {
                        if (askedPassword.add(it.requestId)) {
                            PairLog.i("Telegram password prompt for ${it.tvName}")
                            TelegramPasswordRequests.ask(context, it)
                        }
                    }
                    if (passwords != null && passwords.isEmpty()) TelegramPasswordRequests.cancel(context)
                    if (System.currentTimeMillis() - twoStepReportedAt > TWO_STEP_REPORT_MS && reportTwoStep(token)) {
                        twoStepReportedAt = System.currentTimeMillis()
                    }
                    val pending = client.pendingTvLogins(token).orEmpty()
                    if (pending.isNotEmpty() || !passwords.isNullOrEmpty()) activeAt = System.currentTimeMillis()
                    for (request in pending) {
                        // A TV this phone just typed the password for was already allowed by that (CAB-73).
                        val justTyped = RecentTvPasswords.covers(request.tvDeviceId)
                        if (PhoneTelegram.autoApproveTvs(context) || justTyped) {
                            if (justTyped) PairLog.i("Telegram TV login for ${request.tvName}: allowed by the password just sent")
                            if (approve(context, client, token, request) && justTyped) RecentTvPasswords.used(request.tvDeviceId)
                        } else if (asked.add(request.tvDeviceId + request.loginLink)) {
                            TelegramTvApprovals.ask(context, request)
                        }
                    }
                    if (pending.isEmpty()) TelegramTvApprovals.cancel(context)
                }
                delay(tvSignInPollDelayMs(PrivateApprovals.appVisible, System.currentTimeMillis() - activeAt))
            }
        }
    }

    /** TVs collect the password before signing in when the account has one (no "incomplete login attempt"). */
    private suspend fun reportTwoStep(token: String): Boolean {
        val session = PhoneTelegram.session(context)
        if (session.state.value !is TelegramState.Ready) return false
        val twoStep = runCatching { session.api.passwordState().hasPassword }.getOrNull() ?: return false
        return client.putTelegramTwoStep(token, twoStep)
    }

    fun stop() {
        job?.cancel()
        job = null
        libraryJob?.cancel()
        libraryJob = null
        trustJob?.cancel()
        trustJob = null
    }

    private var libraryJob: Job? = null

    /**
     * Spec 004 US3: keeps the household catalog in step with the library channel from the phone too,
     * so a video shared into the channel appears without a TV being on. Titles the phone registers
     * carry the caption or file name; a title matched on the phone is never overwritten by this.
     */
    /** Every minute: end due TV sessions, and remind about temporary TVs that are still paired near checkout. */
    private fun startTrustWork() {
        if (trustJob?.isActive == true) return
        trustJob = scope.launch {
            while (isActive) {
                val token = store.accountToken
                if (!token.isNullOrBlank()) {
                    if (PhoneTelegram.wasLinked(context)) runCatching { endDueSessions(context, client, token) }
                    runCatching { TvCheckoutReminders.check(context, client, token) }
                }
                delay(TRUST_POLL_MS)
            }
        }
    }

    private var trustJob: Job? = null

    private fun startLibrarySync() {
        if (libraryJob?.isActive == true) return
        libraryJob = scope.launch {
            while (isActive) {
                val token = store.accountToken
                val session = if (PhoneTelegram.wasLinked(context)) PhoneTelegram.session(context) else null
                val chatId = if (token.isNullOrBlank()) null else client.telegramLink(token)?.chatId
                if (session == null || chatId == null) { delay(RETRY_MS); continue }
                val ready = withTimeoutOrNull(30_000) { session.state.first { it is TelegramState.Ready } }
                if (ready == null) { delay(RETRY_MS); continue }
                val sync = phoneLibrarySync(store, client, session.api, chatId)
                val watching = sync.watch(this)
                runCatching { sync.fullScan() }
                    .onSuccess { PairLog.i("Telegram library scan on phone: $it video(s)") }
                    .onFailure { PairLog.e("Telegram library scan on phone failed", it) }
                watching.join()
            }
        }
    }

    companion object {
        /** The phone's sync of the library channel with the catalog; also used by auto-add after it forwarded videos. */
        fun phoneLibrarySync(store: PairingStore, client: CatalogClient, api: app.cablegram.telegram.TelegramApi, chatId: Long) = TelegramLibrarySync(
            api = api,
            chatId = chatId,
            register = { video -> store.accountToken?.let { client.registerTelegramVideo(it, video) } },
            reconcile = { keys -> store.accountToken?.let { client.reconcileTelegramVideos(it, keys) } },
            onChanged = { PhoneTelegram.libraryScanned.tryEmit(Unit) },
            hints = { found ->
                store.accountToken?.let { client.postTelegramHints(it, found) }
                PairLog.i("Telegram channel: ${found.size} TMDB reference(s) sent")
            },
        )

        /** Two-step verification rarely changes; checked again every 10 minutes. */
        private const val TWO_STEP_REPORT_MS = 10 * 60_000L
        private const val RETRY_MS = 30_000L
        /** How often a phone without a Telegram session asks whether the household uses Telegram (before it looks for waiting TVs). */
        private const val LINK_CHECK_MS = 60_000L
        private const val TRUST_POLL_MS = 60_000L

        /** Approves one TV login with the phone's session and reports the outcome (no secrets). False: not tried yet. */
        suspend fun approve(context: Context, client: CatalogClient, token: String, request: PendingTvLogin): Boolean {
            val session = PhoneTelegram.session(context)
            val ready = withTimeoutOrNull(20_000) { session.state.first { it is TelegramState.Ready } }
            if (ready == null) {
                PairLog.i("Telegram TV login ${PairLog.pinTail(request.requestId)}: phone session not ready")
                return false // stays pending; the TV keeps posting fresh links until the phone is ready
            }
            // The TV may only get the household's Telegram. A phone still signed in to another account (it switched
            // Cablegram accounts) would make the TV ask for that account's password and then refuse it: the newest
            // connection wins, so that old session is signed out here and the owner is asked to connect the right one.
            val me = (ready as TelegramState.Ready).user
            val link = client.telegramLink(token)
            val expected = link?.userId
            if (link?.linked == true && expected != null && expected != me.id) {
                PairLog.w("Telegram TV login ${PairLog.pinTail(request.requestId)}: phone is signed in to another Telegram account; signing it out")
                PhoneTelegram.signOutStale(context, me.displayName, link.displayName)
                return true
            }
            // Verified approval: only a Cablegram session is accepted, and it is identified exactly, so the
            // phone can end that TV's session later even when the TV is off (US8), and never another one.
            val outcome = session.approveTvLogin(request.loginLink, session.clientApiId)
            val error = (outcome.exceptionOrNull() as? TgException)?.name?.let(::telegramErrorName)
            client.postTvLoginResult(token, request.requestId, if (outcome.isSuccess) "approved" else "failed", error)
            val identified = outcome.getOrNull()?.session
            if (identified != null) client.putTvTelegramSession(token, request.tvDeviceId, identified.id)
            else if (outcome.isSuccess) PairLog.w("Telegram TV session not listed for ${PairLog.pinTail(request.tvDeviceId)}; it cannot be ended remotely")
            PairLog.i("Telegram TV login for ${request.tvName}: ${if (outcome.isSuccess) "approved" else "failed $error"}")
            return true
        }

        /** Ends every TV session the control plane lists as due (TV removed, signed out, expired, Telegram disconnected). */
        suspend fun endDueSessions(context: Context, client: CatalogClient, token: String) {
            val due = client.dueTvTelegramSessions(token).orEmpty()
            if (due.isEmpty()) return
            val session = PhoneTelegram.session(context)
            if (withTimeoutOrNull(20_000) { session.state.first { it is TelegramState.Ready } } == null) return
            for (item in due) {
                val id = item.telegramSessionId.toLongOrNull() ?: continue
                try {
                    val live = session.api.activeSessions()
                    if (live.none { it.id == id }) {
                        client.reportTvSessionEnded(token, item.tvDeviceId, "already_gone")
                    } else {
                        session.api.terminateSession(id)
                        client.reportTvSessionEnded(token, item.tvDeviceId, "terminated")
                        PairLog.i("Ended Telegram session of TV ${PairLog.pinTail(item.tvDeviceId)} (${item.reason})")
                    }
                } catch (e: TgException) {
                    // Stays due and is retried on the next round.
                    client.reportTvSessionEnded(token, item.tvDeviceId, "failed", telegramErrorName(e.name))
                }
            }
        }

        /** The server accepts Telegram error names only (`^[A-Z0-9_ ]{1,80}$`). */
        internal fun telegramErrorName(raw: String): String =
            raw.uppercase().replace(Regex("[^A-Z0-9_ ]"), " ").trim().take(80).ifBlank { "UNKNOWN" }
    }
}

/**
 * How long until the next look for TV sign-ins. Quick while Cablegram is in front (the password screen opens by itself
 * then) and for two minutes after a TV asked for something, since its next step follows within seconds; 5 s otherwise
 * (CAB-73).
 */
internal fun tvSignInPollDelayMs(appVisible: Boolean, sinceActivityMs: Long): Long =
    if (appVisible || sinceActivityMs < 2 * 60_000L) 1_500L else 5_000L

/** "Allow <TV> to use your Telegram?" when automatic approval is off. */
object TelegramTvApprovals {
    private const val CHANNEL = "telegram_tv_login"
    private const val NOTIFICATION_ID = 7304
    internal const val ACTION_ALLOW = "app.cablegram.phone.telegram.ALLOW_TV"
    internal const val ACTION_DENY = "app.cablegram.phone.telegram.DENY_TV"
    internal const val EXTRA_REQUEST = "request_id"

    /** Allow approves the request the user was shown, never another one the server lists. */
    internal fun requestToApprove(pending: List<PendingTvLogin>?, requestId: String): PendingTvLogin? =
        pending?.firstOrNull { it.requestId == requestId }

    fun ask(context: Context, request: PendingTvLogin) {
        val ui = context.deviceLanguageResources()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, ui.getString(R.string.ui_telegram_sign_in_for_tvs_168c1b), NotificationManager.IMPORTANCE_HIGH))
        }
        fun action(name: String, code: Int) = PendingIntent.getBroadcast(
            context, code,
            // Only the request id travels in the intent; the login link is fetched again on Allow.
            Intent(context, TelegramTvApprovalReceiver::class.java).setAction(name).putExtra(EXTRA_REQUEST, request.requestId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(context)
        val notification = builder
            .setSmallIcon(R.drawable.ic_stat_cablegram)
            .setContentTitle(ui.getString(R.string.ui_let_use_your_telegram_814f87, request.tvName))
            .setStyle(Notification.BigTextStyle().bigText(
                ui.getString(R.string.ui_wants_to_play_videos_from_your_cablegram_library_chann_84f55e, request.tvName),
            ))
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, ui.getString(R.string.ui_allow_e213c1), action(ACTION_ALLOW, 11)).build())
            .addAction(Notification.Action.Builder(null, ui.getString(R.string.ui_don_t_allow_9803bd), action(ACTION_DENY, 12)).build())
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }
}

/**
 * "A TV wants to play a Telegram video" on a phone that has no Telegram session to approve it with: tapping opens Cablegram, where a card
 * leads to Connect Telegram. The TV keeps waiting ("Approve on your phone") until a connected phone allows it.
 */
object TelegramConnectNeeded {
    private const val CHANNEL = "telegram_tv_login"
    private const val NOTIFICATION_ID = 7305

    fun ask(context: Context, request: PendingTvLogin) {
        val ui = context.deviceLanguageResources()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, ui.getString(R.string.ui_telegram_sign_in_for_tvs_168c1b), NotificationManager.IMPORTANCE_HIGH))
        }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 13, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(context)
        val notification = builder
            .setSmallIcon(R.drawable.ic_stat_cablegram)
            .setContentTitle(ui.getString(R.string.telegram_connect_needed_title))
            .setStyle(Notification.BigTextStyle().bigText(ui.getString(R.string.telegram_connect_needed_body, request.tvName)))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }
}

class TelegramTvApprovalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val requestId = intent.getStringExtra(TelegramTvApprovals.EXTRA_REQUEST) ?: return
        TelegramTvApprovals.cancel(context)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val store = PairingStore(context)
                val token = store.accountToken ?: return@launch
                val client = CatalogClient(store.apiBaseUrl, store)
                when (intent.action) {
                    TelegramTvApprovals.ACTION_DENY -> client.postTvLoginResult(token, requestId, "denied")
                    TelegramTvApprovals.ACTION_ALLOW -> {
                        // The TV may have posted a fresher link since the notification; approve the current one
                        // of the same request. Never another request: the user allowed this one only.
                        val request = TelegramTvApprovals.requestToApprove(client.pendingTvLogins(token), requestId)
                        request?.let { TelegramTvApprovalWatcher.approve(context, client, token, it) }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}

/** One hour before a temporary TV's end time: "Sign out now" or "Extend" (spec 004 US8). */
object TvCheckoutReminders {
    private const val CHANNEL = "tv_checkout"
    internal const val ACTION_SIGN_OUT = "app.cablegram.phone.tv.SIGN_OUT_NOW"
    internal const val ACTION_EXTEND = "app.cablegram.phone.tv.EXTEND"
    internal const val EXTRA_TV = "tv_device_id"

    suspend fun check(context: Context, client: CatalogClient, token: String) {
        val tvs = client.householdTvs(token).orEmpty()
        val prefs = context.getSharedPreferences("cablegram_tv_reminders", Context.MODE_PRIVATE)
        val now = java.time.Instant.now()
        for (tv in tvs) {
            val trust = tv.toTrust()
            val key = "${tv.id}@${trust.expiresAt}"
            if (!TvTrustRules.reminderDue(trust, now) || prefs.getBoolean(key, false)) continue
            remind(context, tv, trust)
            prefs.edit().putBoolean(key, true).apply()
        }
    }

    private fun remind(context: Context, tv: MeDevice, trust: TvTrust) {
        val ui = context.deviceLanguageResources()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, ui.getString(R.string.ui_temporary_tv_reminders_b50239), NotificationManager.IMPORTANCE_HIGH))
        }
        fun action(name: String, code: Int) = PendingIntent.getBroadcast(
            context, code + tv.id.hashCode(),
            Intent(context, TvCheckoutReceiver::class.java).setAction(name).putExtra(EXTRA_TV, tv.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val name = tv.displayName ?: ui.getString(R.string.ui_your_temporary_tv_fd49e9)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(context)
        val notification = builder
            .setSmallIcon(R.drawable.ic_stat_cablegram)
            .setContentTitle(ui.getString(R.string.ui_is_still_paired_0d5a10, name))
            .setContentText(ui.getString(R.string.ui_it_will_be_unpaired_4f9898, trust.expiresAt?.let(::formatCheckout) ?: "soon"))
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, ui.getString(R.string.ui_sign_out_now_71de23), action(ACTION_SIGN_OUT, 21)).build())
            .addAction(Notification.Action.Builder(null, ui.getString(R.string.ui_extend_a_day_c30370), action(ACTION_EXTEND, 22)).build())
            .build()
        runCatching { manager.notify(7400 + (tv.id.hashCode() and 0xff), notification) }
    }
}

class TvCheckoutReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val tvId = intent.getStringExtra(TvCheckoutReminders.EXTRA_TV) ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val store = PairingStore(context)
                val token = store.accountToken ?: return@launch
                val client = CatalogClient(store.apiBaseUrl, store)
                when (intent.action) {
                    TvCheckoutReminders.ACTION_SIGN_OUT -> client.revokeDevice(tvId, token)
                    TvCheckoutReminders.ACTION_EXTEND -> {
                        val tv = client.householdTvs(token)?.firstOrNull { it.id == tvId } ?: return@launch
                        val trust = tv.toTrust()
                        val end = trust.expiresAt ?: return@launch
                        client.setTvTrust(token, tvId, trust.copy(expiresAt = end.plus(TvTrustRules.EXTEND_BY)))
                    }
                }
                context.getSystemService(NotificationManager::class.java)?.cancel(7400 + (tvId.hashCode() and 0xff))
            } finally {
                pending.finish()
            }
        }
    }
}
