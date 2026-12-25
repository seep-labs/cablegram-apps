package app.cablegram.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * T075 / R-5 (Constitution VI): while the phone is paired, poll the control
 * plane for private playback requests raised by the TV and surface each as a
 * high-priority notification with Allow / Not now actions. Approval redeems
 * the one-time token the TV uses; deny / expiry means the TV never starts
 * playback.
 *
 * The watcher runs inside [LanLibraryService] so the phone shows one ongoing
 * notification; only an actual request produces an approval notification.
 */
class ApprovalWatcher(private val context: Context, private val scope: CoroutineScope) {
    private val store = PairingStore(context)
    // Read per call so switching servers takes effect without restarting the service.
    private val client get() = CatalogClient(store.apiBaseUrl, store)
    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            val seen = mutableSetOf<String>()
            while (isActive) {
                val token = store.accountToken
                if (token.isNullOrBlank()) {
                    PrivateApprovals.pending.value = emptyList()
                } else {
                    runCatching { client.fetchAllPendingApprovals(token) }.onSuccess { pending ->
                        // The in-app card reads this, so the app does not poll a second time.
                        PrivateApprovals.pending.value = pending
                        // Notify only new attempts; an approved/denied/expired attempt stays out.
                        pending.filter { seen.add(it.attemptId) }.forEach { approval ->
                            PairLog.i("Approval pending kind=${approval.kind} attempt=${PairLog.pinTail(approval.attemptId)} title=${approval.title}")
                            PrivateApprovals.notifyPending(context, approval)
                        }
                        // Withdrawn, expired, or answered elsewhere: drop the
                        // stale notification so it cannot be approved late.
                        val live = pending.map { it.attemptId }.toSet()
                        seen.filterNot { it in live }.forEach { gone ->
                            PrivateApprovals.cancelNotification(context, gone)
                            seen.remove(gone)
                        }
                    }.onFailure { PairLog.e("Approval watch poll failed", it) }
                }
                delay(approvalPollDelayMs(PrivateApprovals.appVisible))
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

}

/** Everything TVs wait for: private titles and, with the profile lock on, profiles to open. */
internal suspend fun CatalogClient.fetchAllPendingApprovals(token: String): List<PendingApproval> =
    fetchPendingProfileRequests(token) + fetchPendingPrivateApprovals(token) + fetchPendingJoinRequests(token)

/** Sends the phone's answer; false when the TV no longer waits or the server could not be reached. */
internal suspend fun CatalogClient.answerApproval(token: String, approval: PendingApproval, allow: Boolean): Boolean =
    when (approval.kind) {
        ApprovalKind.Profile -> answerProfileRequest(token, approval.attemptId, allow)
        ApprovalKind.Playback -> if (allow) approvePrivatePlayback(token, approval.attemptId) != null else denyPrivatePlayback(token, approval.attemptId)
        ApprovalKind.PhoneJoin -> answerJoinRequest(token, approval.attemptId, allow, approval.joinCode)
    }

/** What to check before letting a phone in: its code, or, from a server that sends none, only who is setting it up. */
internal fun joinRequestHint(ui: Resources, approval: PendingApproval): String =
    approval.joinCode?.let { ui.getString(R.string.join_request_check_code, it) } ?: ui.getString(R.string.join_request_no_code)

/** The one poll for pending approvals: quick while the app is on screen, slow in the background. */
internal fun approvalPollDelayMs(appVisible: Boolean): Long = if (appVisible) 6_000L else 15_000L

/**
 * [ApprovalWatcher] runs only while a TV is paired, but a new phone can ask to join before there is one. While the app is
 * open, this calls [check] whenever [needed] says nothing else is watching. The first check waits: opening the app does one.
 */
internal suspend fun checkWhileOpen(open: Flow<Boolean>, needed: () -> Boolean, check: () -> Unit) = open.collectLatest { visible ->
    while (visible) {
        delay(approvalPollDelayMs(appVisible = true))
        if (needed()) check()
    }
}

object PrivateApprovals {
    /** What the single poller ([ApprovalWatcher]) last saw; the in-app approval card shows this list. */
    val pending = MutableStateFlow<List<PendingApproval>>(emptyList())
    /** True while the app is on screen. */
    @Volatile var appVisible = false
    private const val CHANNEL_ID = "private_approvals"
    /** Channel of the removed standalone watcher service; deleted so it leaves system settings. */
    private const val LEGACY_WATCH_CHANNEL_ID = "private_approvals_watcher"
    const val ACTION_APPROVE = "app.cablegram.phone.PRIVATE_APPROVE"
    const val ACTION_DENY = "app.cablegram.phone.PRIVATE_DENY"
    const val EXTRA_ATTEMPT_ID = "attempt_id"
    const val EXTRA_KIND = "kind"
    const val EXTRA_JOIN_CODE = "join_code"

    fun notifyPending(context: Context, approval: PendingApproval) {
        val ui = context.deviceLanguageResources()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, ui.getString(R.string.ui_playback_approvals_e4b945), NotificationManager.IMPORTANCE_HIGH))
        fun action(name: String, code: Int) = PendingIntent.getBroadcast(
            context,
            code,
            Intent(context, PrivateApprovalReceiver::class.java).setAction(name)
                .putExtra(EXTRA_ATTEMPT_ID, approval.attemptId)
                .putExtra(EXTRA_KIND, approval.kind.name)
                .putExtra(EXTRA_JOIN_CODE, approval.joinCode),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val tv = approval.tvName?.takeIf { it.isNotBlank() } ?: ui.getString(R.string.ui_your_tv_f04452)
        val (title, text) = when (approval.kind) {
            ApprovalKind.Profile -> ui.getString(R.string.ui_wants_to_open_5ee092, tv, approval.title ?: ui.getString(R.string.ui_a_profile_4913b3)) to
                if (approval.sharedTv) ui.getString(R.string.ui_other_accounts_use_this_tv_too_allow_it_only_if_you_ar_7a66a8) else ui.getString(R.string.ui_allow_it_only_if_you_are_at_that_tv_2f7976)
            ApprovalKind.Playback -> ui.getString(R.string.ui_wants_to_play_a_private_title_b90ffa, tv) to (approval.title ?: ui.getString(R.string.ui_a_private_title_is_waiting_for_your_approval_43ca2a))
            ApprovalKind.PhoneJoin -> ui.getString(R.string.join_request_from, approval.title ?: ui.getString(R.string.join_request_new_phone)) to joinRequestHint(ui, approval)
        }
        val allowLabel = if (approval.kind != ApprovalKind.Playback) ui.getString(R.string.ui_allow_e213c1) else ui.getString(R.string.ui_allow_once_168511)
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_stat_cablegram)
            .setCategory(Notification.CATEGORY_REMINDER)
            // Tapping opens the app, where the same request is shown as a card.
            .setContentIntent(PhoneActivity.openIntent(context))
            .addAction(
                Notification.Action.Builder(null, allowLabel, action(ACTION_APPROVE, approval.attemptId.hashCode()))
                    // Letting a phone in gives it the whole account: on a locked phone it needs the unlock, as on iPhone.
                    .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && approval.kind == ApprovalKind.PhoneJoin) setAuthenticationRequired(true) }
                    .build(),
            )
            .addAction(Notification.Action.Builder(null, ui.getString(R.string.ui_not_now_a0e63d), action(ACTION_DENY, approval.attemptId.hashCode() + 1)).build())
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(notifyId(approval.attemptId), notification) }
    }

    /** T075: dismiss the OS notification after responding from inside the app. */
    fun cancelNotification(context: Context, attemptId: String) {
        context.getSystemService(NotificationManager::class.java)?.cancel(notifyId(attemptId))
    }

    fun deleteLegacyChannel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.deleteNotificationChannel(LEGACY_WATCH_CHANNEL_ID) }
    }

    private fun notifyId(attemptId: String) = 2000 + (attemptId.hashCode() and 0xFFFF)
}

/** Handles Allow once / Not now from an approval notification, even when no service is running. */
class PrivateApprovalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val attemptId = intent.getStringExtra(PrivateApprovals.EXTRA_ATTEMPT_ID) ?: return
        val action = intent.action
        val kind = runCatching { ApprovalKind.valueOf(intent.getStringExtra(PrivateApprovals.EXTRA_KIND).orEmpty()) }
            .getOrDefault(ApprovalKind.Playback)
        val pending = goAsync()
        PrivateApprovals.cancelNotification(context, attemptId)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val store = PairingStore(context)
                val token = store.accountToken
                if (token.isNullOrBlank()) return@launch
                val client = CatalogClient(store.apiBaseUrl, store)
                val allow = when (action) {
                    PrivateApprovals.ACTION_APPROVE -> true
                    PrivateApprovals.ACTION_DENY -> false
                    else -> return@launch
                }
                val approval = PendingApproval(attemptId = attemptId, kind = kind, joinCode = intent.getStringExtra(PrivateApprovals.EXTRA_JOIN_CODE))
                runCatching { client.answerApproval(token, approval, allow) }
                    .onSuccess { ok -> PairLog.i("${if (allow) "Approval" else "Deny"} sent kind=$kind ok=$ok attempt=${PairLog.pinTail(attemptId)}") }
                    .onFailure { PairLog.e("${if (allow) "Approval" else "Deny"} failed kind=$kind attempt=${PairLog.pinTail(attemptId)}", it) }
            } finally {
                pending.finish()
            }
        }
    }
}
