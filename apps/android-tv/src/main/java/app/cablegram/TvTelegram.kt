package app.cablegram

import android.content.Context
import android.os.Build
import app.cablegram.data.ApiException
import app.cablegram.data.CablegramApi
import app.cablegram.data.PairLog
import app.cablegram.telegram.TdlibTelegramApi
import app.cablegram.telegram.TelegramApi
import app.cablegram.telegram.TelegramDatabaseKey
import app.cablegram.telegram.TelegramLibrarySync
import app.cablegram.telegram.TelegramRole
import app.cablegram.telegram.TelegramSession
import app.cablegram.discovery.*
import app.cablegram.ui.TvDiscoveryStorage
import dev.g000sha256.tdl.TdlClient
import app.cablegram.telegram.TelegramState
import app.cablegram.telegram.TgParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The password step when Telegram asks for it: [checking] while a password is on its way, which keeps it busy instead of
 * flashing the keyboard choice (CAB-73). An open phone prompt's code and message carry over from [shown].
 */
internal fun passwordStatus(hint: String, shown: TvTelegramStatus, checking: Boolean): TvTelegramStatus.NeedsPassword {
    return when (shown) {
        is TvTelegramStatus.NeedsPassword -> TvTelegramStatus.NeedsPassword(hint, checking, null, shown.phoneRequestError, shown.phoneCode, shown.phoneSentAt)
        is TvTelegramStatus.NotSignedIn -> TvTelegramStatus.NeedsPassword(hint, checking, null, shown.phoneRequestError, shown.phoneCode, shown.phoneSentAt)
        else -> TvTelegramStatus.NeedsPassword(hint, busy = checking)
    }
}

/** "Ask my phone again" sends a new prompt only after this; sooner it keeps the open one (CAB-73). */
internal const val PHONE_REASK_MS = 30_000L

/** What the TV shows about Telegram in Settings (spec 004 US2). */
/** This TV has started signing in to the household's Telegram but can't stream from it yet. */
fun TvTelegramStatus.isSigningIn(): Boolean =
    this is TvTelegramStatus.NotSignedIn || this is TvTelegramStatus.Connecting || this is TvTelegramStatus.WaitingForPhone || this is TvTelegramStatus.NeedsPassword

sealed interface TvTelegramStatus {
    /** The household hasn't connected Telegram (or this build has no Telegram credentials). */
    data object Off : TvTelegramStatus
    /**
     * Nobody has linked Telegram to this household yet. The owner can do it from this TV by scanning its QR code
     * in the Telegram app: the way in for a household with no Cablegram phone app (an iPhone with the web app).
     */
    data object CanConnect : TvTelegramStatus
    data object Connecting : TvTelegramStatus
    /**
     * The household linked Telegram, but this TV hasn't signed in and the viewer hasn't asked it to. Nothing goes to
     * Telegram's login until they do: with two-step verification ([twoStep] true, or null when unknown) the password is
     * collected first, so Telegram never reports an "incomplete login attempt" for a sign-in the viewer walked away from.
     */
    data class NotSignedIn(
        val twoStep: Boolean?,
        val phoneRequestError: String? = null,
        val phoneCode: String? = null,
        /** When the phone prompt reached the server; null while it is still being sent (CAB-73). */
        val phoneSentAt: Long? = null,
    ) : TvTelegramStatus
    /**
     * Waiting for the household phone to approve [link]; [since] is when waiting began (QR fallback after 20 s).
     * [standalone]: the owner chose to connect from this TV, so no phone is asked and the QR code shows at once.
     */
    data class WaitingForPhone(val link: String, val since: Long, val standalone: Boolean = false) : TvTelegramStatus
    data class Connected(val name: String, val libraryChatId: Long?) : TvTelegramStatus
    /**
     * The phone approved this TV, but the account has two-step verification: Telegram wants the password
     * on the new device too (as Telegram Desktop does after a QR scan). [error] explains a rejected try.
     */
    data class NeedsPassword(
        val hint: String,
        val busy: Boolean = false,
        val error: String? = null,
        val phoneRequestError: String? = null,
        /** The check code of the key the phone should seal to ([app.cablegram.telegram.PasswordSeal.checkCode]). */
        val phoneCode: String? = null,
        /** When the phone prompt reached the server; null while it is still being sent (CAB-73). */
        val phoneSentAt: Long? = null,
    ) : TvTelegramStatus
    data class Problem(val message: String) : TvTelegramStatus
    /** A temporary TV: Telegram titles play through the owner's phone; nothing Telegram is stored here. */
    data object ThroughPhone : TvTelegramStatus
}

/**
 * The TV's own Telegram session (spec 004 US2). Each TV is its own Telegram device; it never copies
 * the phone's session (FR-002). It starts only when the household has linked Telegram, and signs in
 * by posting its login link for the household phone to approve (FR-003), with a QR code as fallback.
 *
 * Each Cablegram account on the TV has its own session, in its own folder (issue #219): only the open account's runs,
 * so one account can never see, use, sign out or wipe another's Telegram (CAB-66), and every account streams its
 * Telegram titles straight from Telegram instead of through its phone.
 */
class TvTelegram(
    private val context: Context,
    private val api: CablegramApi,
    /** The library changed because of the channel (new or deleted videos): refresh what the TV shows. */
    private val onLibraryChanged: () -> Unit = {},
    private val resources: () -> android.content.res.Resources,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow<TvTelegramStatus>(TvTelegramStatus.Off)
    val status: StateFlow<TvTelegramStatus> = _status.asStateFlow()

    @Volatile private var session: TelegramSession? = null
    @Volatile private var activeApi: TelegramApi? = null
    @Volatile private var activeTdl: TdlClient? = null
    private var watchJob: Job? = null
    private var syncJob: Job? = null
    @Volatile private var token: String? = null
    @Volatile private var expectedUserId: Long? = null
    /** The Telegram account's name the household uses, for telling which account to sign in with. */
    @Volatile private var expectedName: String? = null
    @Volatile private var libraryChatId: Long? = null

    /** #245: a library channel post's photo (a title's poster) through this TV's own Telegram; null without one. */
    suspend fun channelPosterPhoto(messageId: Long): ByteArray? {
        val current = session ?: return null
        val chatId = libraryChatId ?: return null
        if (current.state.value !is TelegramState.Ready) return null
        return current.api.messagePhoto(chatId, messageId)
    }
    @Volatile private var linkedPhoneId: String? = null
    /** The owner chose "Connect Telegram on this TV" for a household nobody has linked yet. */
    @Volatile private var standalone = false
    /** The viewer chose to sign this TV in: only then does its login link go to the phone (see [NotSignedIn]). */
    @Volatile private var armed = false
    /** The two-step password collected before signing in; handed to Telegram once it asks, then forgotten. */
    @Volatile private var heldPassword: String? = null
    @Volatile private var twoStep: Boolean? = null
    /** The newest login link TDLib made while nobody had asked to sign in yet. */
    @Volatile private var unpostedLink: String? = null
    /**
     * A password was given and Telegram hasn't answered yet (CAB-73): the password step stays "signing in" until Ready or
     * a rejection, even while TDLib is between states, and a second password or phone prompt can't start meanwhile.
     */
    @Volatile private var checkingPassword = false

    private val prefs = context.getSharedPreferences("cablegram_tv_trust", Context.MODE_PRIVATE)

    private val _viaPhone = MutableStateFlow(prefs.getBoolean(PREF_VIA_PHONE, false))

    /**
     * The viewer chose to always play Telegram titles through the phone while this TV isn't signed in to Telegram, so the
     * TV stops asking. Signing in on the TV still wins: a signed-in TV streams straight from Telegram.
     */
    val viaPhone: StateFlow<Boolean> = _viaPhone.asStateFlow()

    fun setViaPhone(value: Boolean) {
        prefs.edit().putBoolean(PREF_VIA_PHONE, value).apply()
        _viaPhone.value = value
    }

    /** The phone that can stream Telegram titles to this TV when it holds no session of its own. */
    fun phoneDeviceId(): String? = linkedPhoneId

    fun hasActiveSession(): Boolean = _status.value is TvTelegramStatus.Connected

    /** False when this TV has no running Telegram session to send it with (for example right after a standalone sign-in). */
    suspend fun sendBotStart(botUsername: String, startParam: String, unblock: Boolean = false): Boolean {
        val tg = activeApi ?: return false
        if (unblock) tg.unblockBot(botUsername)
        tg.sendBotStartMessage(botUsername, startParam)
        return true
    }

    fun discoveryGraph(accountId: String): DiscoveryGraph? {
        if (sessionAccount != accountId) return null
        val tdl = activeTdl ?: return null
        return DiscoveryGraph.create(
            transport = TdlibDiscoveryTransport(tdl),
            storage = TvDiscoveryStorage(context, accountId),
            libraryChatId = libraryChatId ?: 0L,
        )
    }

    fun wipeDiscovery(accountId: String) {
        TvDiscoveryStorage(context, accountId).clear()
    }

    val configured: Boolean get() = true

    /** The TV account (pairing session) that is open: [ensureSession] starts its session. */
    @Volatile private var account: String? = null

    /** The account whose session runs now; null when none does. */
    @Volatile private var sessionAccount: String? = null

    /** The application's Telegram credentials, kept from the last start to log a stored session out later. */
    @Volatile private var lastCredentials: app.cablegram.telegram.TelegramClientCredentials? = null

    /** Called after the library loads (and on refreshes): follows the household link of [accountId]. */
    fun sync(currentToken: String, accountId: String?) {
        if (!configured || accountId == null) return
        // Another account's profile opened: its session closes (still signed in) before anything runs with this token.
        if (account != accountId) {
            closeSession()
            linkedPhoneId = null
        }
        token = currentToken
        account = accountId
        scope.launch {
            val link = runCatching { api.telegramLink(currentToken) }
                .onFailure { PairLog.e("Telegram link check failed", it) }
                .getOrNull() ?: return@launch
            // Another profile opened while this was asked: its own sync decides.
            if (account != accountId) return@launch
            linkedPhoneId = link.phoneDeviceId
            twoStep = link.twoStep
            prefs.edit()
                .putBoolean(PREF_TEMPORARY, link.trustLevel == "temporary")
                .putLong(PREF_ACTIVE, System.currentTimeMillis())
                .apply()
            (_status.value as? TvTelegramStatus.NotSignedIn)?.let { if (it.twoStep != link.twoStep) _status.value = it.copy(twoStep = link.twoStep) }
            if (link.telegramDirect && !link.logoutRequired) session?.retryStartup()
            when {
                link.logoutRequired -> {
                    signOutCurrent()
                    runCatching { api.telegramLogoutAck(currentToken) }
                }
                !link.linked -> if (session == null) {
                    _status.value = if (link.trustLevel == "home" && link.telegramDirect) TvTelegramStatus.CanConnect else TvTelegramStatus.Off
                }
                !link.telegramDirect -> {
                    // A temporary TV without the owner's opt-in holds no Telegram session at all (US8).
                    if (session != null || TelegramDatabaseKey(context, accountId).hasLocalData()) signOutCurrent()
                    _status.value = TvTelegramStatus.ThroughPhone
                }
                else -> {
                    expectedUserId = link.userId
                    expectedName = link.displayName
                    libraryChatId = link.chatId
                    ensureSession()
                    // Back from another account: the session is still signed in, so restart its sync and status.
                    val current = session
                    val ready = current?.state?.value as? TelegramState.Ready
                    if (current != null && ready != null) onState(current, ready)
                }
            }
        }
    }

    /**
     * Signs this TV in by QR code for a household nobody has linked, then links it (see [onState]). Only the owner
     * starts this, from Settings, and only while the household has no link. Elsewhere a TV never creates a channel.
     */
    fun connectStandalone() {
        if (!configured || session != null || _status.value != TvTelegramStatus.CanConnect) return
        standalone = true
        expectedUserId = null
        libraryChatId = null
        ensureSession()
    }

    /** The owner backed out of [connectStandalone] before finishing. */
    fun cancelConnect() {
        if (!standalone) return
        signOutCurrent()
        // Still an account with no Telegram on a home TV: it can try again, so Settings and the Telegram tab stay.
        _status.value = TvTelegramStatus.CanConnect
    }

    /**
     * The two-step verification password, typed on the TV or sealed from the phone; it goes to Telegram only, never to
     * Cablegram. Before signing in it is held and the sign-in starts now; Telegram gets it as soon as it asks.
     */
    fun submitPassword(password: String) {
        if (checkingPassword) return
        if (_status.value is TvTelegramStatus.NotSignedIn) {
            beginSignIn(password)
            return
        }
        val current = session ?: return
        checkingPassword = true
        (_status.value as? TvTelegramStatus.NeedsPassword)?.let { _status.value = it.copy(busy = true, error = null) }
        current.submitPassword(password)
    }

    /** The viewer chose to sign in, for an account without two-step verification (or one they say has none). */
    fun signInWithoutPassword() {
        if (_status.value is TvTelegramStatus.NotSignedIn) beginSignIn(null)
    }

    private fun beginSignIn(password: String?) {
        heldPassword = password
        checkingPassword = password != null
        armed = true
        val link = unpostedLink
        if (session != null && link != null) {
            unpostedLink = null
            scope.launch { offerLink(link) }
        } else {
            _status.value = TvTelegramStatus.Connecting
            ensureSession()
        }
    }

    private var passwordJob: Job? = null
    private var passwordRequestedAt = 0L

    /** Withdraw the phone prompt when the viewer changes keyboard or leaves the password screen. */
    fun cancelPhonePasswordRequest() {
        passwordJob?.cancel()
        passwordJob = null
        passwordRequestedAt = 0L
        setPhoneRequestError(null)
        setPhoneCode(null)
    }

    /** The phone prompt's problem, shown on whichever password step is up. */
    private fun setPhoneRequestError(message: String?) {
        when (val current = _status.value) {
            is TvTelegramStatus.NeedsPassword -> _status.value = current.copy(phoneRequestError = message)
            is TvTelegramStatus.NotSignedIn -> _status.value = current.copy(phoneRequestError = message)
            else -> Unit
        }
    }

    /**
     * Shows the check code of the key the phone is asked to seal to (null: no request open), and [sentAt], when the
     * prompt reached the server (null: still being sent).
     */
    private fun setPhoneCode(code: String?, sentAt: Long? = null) {
        when (val current = _status.value) {
            is TvTelegramStatus.NeedsPassword -> _status.value = current.copy(phoneCode = code, phoneSentAt = sentAt)
            is TvTelegramStatus.NotSignedIn -> _status.value = current.copy(phoneCode = code, phoneSentAt = sentAt)
            else -> Unit
        }
    }

    private fun waitingForPassword(status: TvTelegramStatus = _status.value) =
        status is TvTelegramStatus.NeedsPassword || status is TvTelegramStatus.NotSignedIn

    /**
     * Asks the household phone to type the Telegram password (a notification with a text field). The phone seals it to a
     * one-time key made here, so the control plane relays bytes it cannot read; the password reaches Telegram only.
     * Safe to call again: a request younger than [PHONE_REASK_MS] is kept, so a double press doesn't ask twice; an older,
     * expired or answered one is replaced by a fresh one, which the phone shows again.
     */
    fun askPhoneForPassword() {
        if (!waitingForPassword() || checkingPassword) return
        val hint = (_status.value as? TvTelegramStatus.NeedsPassword)?.hint.orEmpty()
        val currentToken = token ?: run {
            setPhoneRequestError(resources().getString(R.string.ui_pair_your_phone_with_this_tv_to_use_its_keyboard_or_ch_4d91e1))
            return
        }
        if (passwordJob?.isActive == true && System.currentTimeMillis() - passwordRequestedAt < PHONE_REASK_MS) return
        setPhoneRequestError(null)
        passwordJob?.cancel()
        passwordRequestedAt = System.currentTimeMillis()
        passwordJob = scope.launch {
            val keys = app.cablegram.telegram.PasswordSeal.newTvKeys()
            val code = app.cablegram.telegram.PasswordSeal.checkCode(keys.publicKey)
            setPhoneCode(code)
            val requestId = try {
                api.postTelegramPasswordRequest(currentToken, keys.publicKey, hint)
            } catch (e: ApiException) {
                // 409 not linked, 403 temporary TV: this TV is asked in Settings only.
                PairLog.i("Telegram password not asked from the phone: ${e.error ?: e.statusCode}")
                setPhoneRequestError(if (e.statusCode == 403 || e.statusCode == 409)
                    resources().getString(R.string.ui_the_phone_keyboard_isn_t_available_for_this_tv_choose__e2ade7)
                else resources().getString(R.string.ui_couldn_t_send_the_phone_prompt_check_your_connection_s_97e9ba))
                return@launch
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                setPhoneRequestError(resources().getString(R.string.ui_couldn_t_send_the_phone_prompt_check_your_connection_s_97e9ba))
                return@launch
            }
            setPhoneCode(code, System.currentTimeMillis())
            PairLog.i("Telegram password asked from the phone")
            // Collected: the sealed bytes are gone from the control plane. Otherwise the request is withdrawn when this
            // stops waiting (signed in on the TV, timed out, replaced), so the phone doesn't keep asking.
            var collected = false
            try {
                while (System.currentTimeMillis() - passwordRequestedAt < PASSWORD_REQUEST_MS && waitingForPassword()) {
                    kotlinx.coroutines.delay(PASSWORD_POLL_MS)
                    val answer = runCatching { api.telegramPasswordRequest(currentToken, requestId) }.getOrNull() ?: continue
                    if (answer.state != "delivered" && answer.state != "pending" && answer.state != "sealed") return@launch
                    val sealed = answer.sealed ?: continue
                    collected = true
                    val password = app.cablegram.telegram.PasswordSeal.open(keys, requestId, sealed)
                    if (password == null) {
                        PairLog.i("Telegram password from the phone could not be opened")
                        return@launch
                    }
                    PairLog.i("Telegram password received from the phone")
                    submitPassword(password)
                    // Signed in, failed, or Telegram refused the password (the phone is then asked once more). Before
                    // signing in this spans the phone's approval too, so it may take a little while.
                    val outcome = kotlinx.coroutines.withTimeoutOrNull(PASSWORD_OUTCOME_MS) {
                        _status.first { it is TvTelegramStatus.Connected || it is TvTelegramStatus.Problem || (it is TvTelegramStatus.NeedsPassword && !it.busy && it.error != null) }
                    }
                    if (outcome is TvTelegramStatus.NeedsPassword) {
                        passwordRequestedAt = 0L
                        askPhoneForPassword()
                    }
                    return@launch
                }
            } finally {
                if (!collected) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        runCatching { api.cancelTelegramPasswordRequest(currentToken, requestId) }
                    }
                }
            }
        }
    }

    /**
     * One account was revoked or removed from a TV that holds others (CAB-37): its Telegram session signs out and its
     * folder goes. The other accounts' sessions stay signed in.
     */
    fun forgetAccount(accountId: String) {
        if (accountId == sessionAccount || accountId == account) {
            PairLog.i("Telegram on TV belonged to a removed account: signing out and wiping")
            signOutCurrent()
            account = null
        } else {
            afterClosing { logOutStored(TelegramDatabaseKey(context, accountId)) }
        }
    }

    /**
     * The TV screen went away (its ViewModel was cleared) but the process lives on. Stops everything and releases
     * TDLib's database, keeping Telegram signed in: TDLib opens a database only once at a time, so the next
     * [TvTelegram] in this process waits for this before it starts (see [ensureSession]).
     */
    fun close() {
        closeSession()
        scope.cancel()
    }

    /**
     * A Telegram sign-in on the pairing screen finished for [accountId]: its database becomes that account's session on
     * this TV. Returns whether it was taken.
     */
    fun adoptStandaloneSession(accountId: String): Boolean = TelegramDatabaseKey(context, accountId).adoptStandalone()

    /**
     * The same Cablegram account paired this TV again, and the server replaced its old sign-in: the Telegram session it
     * had here stays signed in, now under [newAccountId], instead of being wiped as a removed account's. When the new
     * sign-in brought its own session (Sign in with Telegram), the newest wins and the old one signs out.
     */
    fun transferOwnership(oldAccountId: String, newAccountId: String) {
        if (sessionAccount == oldAccountId || account == oldAccountId) {
            closeSession()
            account = null
        }
        afterClosing {
            val from = TelegramDatabaseKey(context, oldAccountId)
            val to = TelegramDatabaseKey(context, newAccountId)
            when {
                !from.hasLocalData() -> Unit
                to.hasLocalData() -> logOutStored(from)
                from.moveTo(to) -> PairLog.i("Telegram on TV: same account paired again; session kept")
            }
        }
    }

    /**
     * Stops the open account's session and releases its database without signing out: another profile opens, or the
     * screen goes. Its next [sync] starts it again.
     */
    private fun closeSession() {
        val current = session
        resetSession()
        _status.value = TvTelegramStatus.Off
        if (current != null) afterClosing { current.api.close() }
    }

    /** Forgets everything about the running session; whoever calls this closes or logs out its client. */
    private fun resetSession() {
        session = null
        sessionAccount = null
        activeApi = null
        activeTdl = null
        standalone = false
        armed = false
        heldPassword = null
        checkingPassword = false
        unpostedLink = null
        postedLink = null
        libraryChatId = null
        expectedUserId = null
        expectedName = null
        watchJob?.cancel()
        watchJob = null
        statusJob?.cancel()
        statusJob = null
        syncJob?.cancel()
        syncJob = null
        phoneLoginJob?.cancel()
        phoneLoginJob = null
        passwordJob?.cancel()
        passwordJob = null
        _phoneLoginPrompt.value?.answer?.cancel()
        _phoneLoginPrompt.value = null
        streamServer?.stop()
        streamServer = null
    }

    /** The open account's Telegram signs out and its folder goes (its household disconnected, a wrong account, …). */
    private fun signOutCurrent() {
        val current = session
        val owner = sessionAccount ?: account
        resetSession()
        _status.value = TvTelegramStatus.Off
        afterClosing {
            if (current != null) {
                withTimeoutOrNull(LOGOUT_MS) { runCatching { current.api.logOut() } }
                current.api.close()
            }
            owner?.let { TelegramDatabaseKey(context, it).wipe() }
        }
    }

    /** Unpair, revocation of the last account, server change: every account's Telegram on this TV signs out and goes. */
    fun signOutAndWipe() {
        val current = session
        resetSession()
        account = null
        _status.value = TvTelegramStatus.Off
        afterClosing {
            if (current != null) {
                withTimeoutOrNull(LOGOUT_MS) { runCatching { current.api.logOut() } }
                current.api.close()
            }
            TelegramDatabaseKey.stored(context).forEach { logOutStored(it) }
            TelegramDatabaseKey(context).wipe()
        }
    }

    /**
     * Drops every Telegram session and database and the image cache this TV holds: after its end time, when
     * a temporary TV sat idle, or when the household disconnected. Safe to call any time.
     */
    fun wipeLocalData() {
        signOutAndWipe()
        afterClosing {
            runCatching { context.cacheDir.deleteRecursively() }
            runCatching { TelegramDatabaseKey(context).wipe() }
        }
    }

    /**
     * Signs out a session that isn't running (another account's), then deletes it. It opens just long enough to log
     * out, so it no longer shows in that person's Telegram devices; offline or without credentials it is only deleted.
     */
    private suspend fun logOutStored(keys: TelegramDatabaseKey) {
        if (keys.hasLocalData()) {
            val credentials = lastCredentials ?: token?.let { runCatching { api.telegramClientCredentials(it) }.getOrNull() }
            if (credentials != null) {
                val tg = TdlibTelegramApi(TdlClient.create())
                try {
                    withTimeoutOrNull(LOGOUT_MS) {
                        coroutineScope {
                            val opened = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                tg.authStates.first { it != app.cablegram.telegram.TgAuthState.WaitParameters }
                            }
                            tg.start(parameters(keys, credentials))
                            if (opened.await() == app.cablegram.telegram.TgAuthState.Ready) tg.logOut()
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Unreadable or already ended: deleting it is all that is left to do.
                } finally {
                    withContext(NonCancellable) { tg.close() }
                }
                PairLog.i("Telegram on TV: another account's session signed out")
            }
        }
        keys.wipe()
    }

    private fun parameters(keys: TelegramDatabaseKey, credentials: app.cablegram.telegram.TelegramClientCredentials) = TgParameters(
        databaseDirectory = keys.databaseDirectory.path,
        filesDirectory = keys.filesDirectory.path,
        databaseKey = keys.databaseKey(),
        apiId = credentials.apiId,
        apiHash = credentials.apiHash,
        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        systemVersion = "Android TV ${Build.VERSION.RELEASE}",
        applicationVersion = "Cablegram ${BuildConfig.VERSION_NAME}",
    )

    /**
     * Runs [block] after every earlier database step (closing a client, logging out, moving a folder) has finished, so
     * no two of them touch a database at once and a session starts only when its folder is in place.
     */
    private fun afterClosing(block: suspend () -> Unit) {
        synchronized(Companion) {
            val previous = closing
            closing = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                previous?.join()
                runCatching { block() }.onFailure { PairLog.e("Telegram on TV: database step failed", it) }
            }
        }
    }

    private fun ensureSession() {
        session?.let { it.retryStartup(); return }
        val owner = account ?: return
        _status.value = TvTelegramStatus.Connecting
        val keys = TelegramDatabaseKey(context, owner)
        sessionAccount = owner
        val tdl = TdlClient.create()
        val tgApi = TdlibTelegramApi(tdl)
        activeTdl = tdl
        activeApi = tgApi
        val created = TelegramSession(
            api = tgApi,
            role = TelegramRole.Tv,
            parameters = {
                // Wait for the previous account's client to release its database and for this folder to be in place.
                synchronized(Companion) { closing }?.join()
                val currentToken = token ?: throw app.cablegram.telegram.TelegramClientUnavailable()
                val credentials = api.telegramClientCredentials(currentToken)
                lastCredentials = credentials
                // A film an earlier run left behind, after a crash say: Android doesn't delete it for us.
                val leftover = TelegramDatabaseKey.clearLeftovers(context)
                if (leftover > 0) PairLog.i("Telegram on TV: ${leftover / 1_000_000} MB left by an earlier run deleted")
                // Every account's downloaded pieces together stay under the cap; this one's folder isn't open yet.
                val trimmed = TelegramDatabaseKey.trimFiles(context, owner, FILES_CAP_BYTES)
                if (trimmed > 0) PairLog.i("Telegram on TV: ${trimmed / 1_000_000} MB of other accounts' files deleted")
                parameters(keys, credentials)
            },
            scope = scope,
        )
        session = created
        created.start()
        watchJob = scope.launch { created.state.collect { onState(created, it) } }
        // Keep the password step's busy flag and rejection message in the status the UI shows.
        statusJob = scope.launch {
            kotlinx.coroutines.flow.combine(created.busy, created.lastError) { busy, error -> busy to error }.collect { (busy, error) ->
                // Telegram rejected the password: the viewer may try again. Cleared before the status changes, so
                // whoever waits for the rejection (the phone prompt) can ask again at once.
                if (error != null) checkingPassword = false
                val current = _status.value
                if (current is TvTelegramStatus.NeedsPassword) _status.value = current.copy(busy = busy || checkingPassword, error = error)
            }
        }
    }

    private var postedLink: String? = null
    private var statusJob: Job? = null

    /** Shows the login link and offers it to the household phone (or, standalone, as a QR code only). */
    private suspend fun offerLink(link: String) {
        val waitingSince = (_status.value as? TvTelegramStatus.WaitingForPhone)?.since ?: System.currentTimeMillis()
        _status.value = TvTelegramStatus.WaitingForPhone(link, waitingSince, standalone)
        // TDLib refreshes the token about every 30 s; each new link goes to the phone again.
        // A standalone sign-in has no phone to ask: the owner scans the code on screen.
        if (!standalone && link != postedLink) {
            postedLink = link
            val currentToken = token ?: return
            try {
                api.postTelegramTvLogin(currentToken, link)
            } catch (e: ApiException) {
                // 409 telegram_not_linked: the household disconnected meanwhile; the QR fallback stays.
                PairLog.i("Telegram TV login not offered: ${e.error ?: e.statusCode}")
            }
        }
    }

    private suspend fun onState(current: TelegramSession, state: TelegramState) {
        PairLog.i("Telegram on TV: ${state.javaClass.simpleName}")
        // A state from a session that has closed meanwhile (another profile opened) must not touch the open one's.
        if (session !== current) return
        when (state) {
            is TelegramState.WaitingForApproval -> {
                // Nobody asked this TV to sign in: keep the link here, so Telegram sees no login attempt (NotSignedIn).
                if (!standalone && !armed) {
                    checkingPassword = false
                    unpostedLink = state.link
                    val asked = _status.value as? TvTelegramStatus.NotSignedIn
                    _status.value = TvTelegramStatus.NotSignedIn(twoStep, asked?.phoneRequestError, asked?.phoneCode, asked?.phoneSentAt)
                    return
                }
                offerLink(state.link)
            }
            is TelegramState.Ready -> {
                checkingPassword = false
                val expected = expectedUserId
                // Signed in to another Telegram account than the household's. The newest connection wins: a Home TV
                // makes it the household's account. A temporary TV never changes the account and signs out (US2).
                if (expected != null && state.user.id != expected &&
                    !(!prefs.getBoolean(PREF_TEMPORARY, false) && replaceHouseholdTelegram(current, state.user))
                ) {
                    signOutCurrent()
                    val wanted = expectedName?.takeIf { it.isNotBlank() }
                    _status.value = TvTelegramStatus.Problem(
                        if (wanted != null) resources().getString(R.string.telegram_signed_in_as_other_account, state.user.displayName, wanted)
                        else resources().getString(R.string.ui_this_tv_was_signed_in_to_a_different_telegram_account__f97fa9),
                    )
                    return
                }
                if (standalone && !linkStandalone(current, state.user)) return
                // Only the household's channel, by id (FR-005); a TV never creates or searches for one,
                // except in the standalone sign-in handled above.
                val library = libraryChatId?.let { current.openLibrary(knownChatId = it, allowCreate = false) }
                _status.value = TvTelegramStatus.Connected(state.user.displayName, library?.chatId)
                library?.let { startSync(current, it.chatId) }
                startPhoneLoginWatch(current)
            }
            is TelegramState.NeedsPassword -> {
                val held = heldPassword
                heldPassword = null
                // TDLib may report the password step again while a password is on its way (CAB-73): stay busy, and keep
                // an open phone prompt's code and message on screen.
                _status.value = passwordStatus(state.hint, _status.value, checking = held != null || checkingPassword)
                // Collected before signing in: Telegram gets it at once. Otherwise the password UI asks for a keyboard.
                if (held != null) current.submitPassword(held)
            }
            is TelegramState.Failed -> {
                checkingPassword = false
                _status.value = TvTelegramStatus.Problem(state.message)
            }
            TelegramState.SignedOut -> {
                checkingPassword = false
                _status.value = TvTelegramStatus.Off
                // Not our own sign-out (that drops the session first): Telegram ended this TV's session.
                if (session === current) startOverAfterSignOut(current)
            }
            else -> {
                val shown = _status.value
                // A TV nobody asked to sign in stays "not signed in" while TDLib works in the background.
                if (shown !is TvTelegramStatus.WaitingForPhone && !(shown is TvTelegramStatus.NotSignedIn && !armed)) _status.value = TvTelegramStatus.Connecting
            }
        }
    }

    /**
     * Telegram ended this TV's session from elsewhere (Settings → Devices on another device, or the account logged out).
     * TDLib closes and deletes its data, so the session is dropped and a fresh one starts: the TV then offers "Connect
     * this TV" again. Keeping the closed one left Settings with an empty Telegram section until the app restarted.
     */
    private fun startOverAfterSignOut(current: TelegramSession) {
        PairLog.i("Telegram ended this TV's session: starting over")
        // This runs inside the old session's watcher: keep it alive until the new session is set up.
        val watcher = watchJob
        watchJob = null
        val keepLink = libraryChatId
        val keepUser = expectedUserId
        val keepName = expectedName
        resetSession()
        libraryChatId = keepLink
        expectedUserId = keepUser
        expectedName = keepName
        // The new session waits for this one to release TDLib's database (see [ensureSession]).
        afterClosing { current.api.close() }
        if (token != null) ensureSession()
        watcher?.cancel()
    }

    /**
     * The standalone sign-in reached Ready: find or create the library channel and link the household to it.
     * False when it failed; the TV has then signed out again and says why.
     */
    private suspend fun linkStandalone(current: TelegramSession, user: app.cablegram.telegram.TgUser): Boolean {
        val currentToken = token
        val chatId = runCatching { current.openLibrary(knownChatId = null, allowCreate = true)?.chatId }.getOrNull()
        val linked = if (currentToken != null && chatId != null) {
            runCatching { api.putTelegramLink(currentToken, user.id, user.displayName, chatId) }
        } else null
        if (linked == null || linked.isFailure) {
            val failure = linked?.exceptionOrNull() as? ApiException
            val taken = failure?.statusCode == 403
            // Only the server's error name or a fixed reason: nothing that could sign anyone in reaches the log.
            val reason = failure?.error ?: "not_ready"
            PairLog.i("Standalone Telegram link failed: $reason")
            signOutCurrent()
            _status.value = TvTelegramStatus.Problem(
                if (taken) resources().getString(R.string.ui_telegram_is_already_connected_for_this_household_ask_t_2ca07e)
                else resources().getString(R.string.ui_couldn_t_set_up_your_telegram_library_check_your_conne_793c9c),
            )
            return false
        }
        standalone = false
        expectedUserId = user.id
        libraryChatId = chatId
        return true
    }

    /**
     * The newest connection wins: this Home TV was just signed in to another Telegram account than the household's, so
     * that account replaces it (its own library channel, found or created). The server tells the household's other TVs
     * to log out of the old account, and its phone signs that one out with a notice. False when the server refused.
     */
    private suspend fun replaceHouseholdTelegram(current: TelegramSession, user: app.cablegram.telegram.TgUser): Boolean {
        val currentToken = token ?: return false
        val chatId = runCatching { current.openLibrary(knownChatId = null, allowCreate = true)?.chatId }.getOrNull() ?: return false
        val replaced = runCatching { api.putTelegramLink(currentToken, user.id, user.displayName, chatId, replace = true) }
        if (replaced.isFailure) {
            PairLog.i("Telegram replace refused: ${(replaced.exceptionOrNull() as? ApiException)?.error ?: "not_ready"}")
            return false
        }
        PairLog.i("Telegram on TV: replaced the household's Telegram account with this one")
        expectedUserId = user.id
        expectedName = user.displayName
        libraryChatId = chatId
        return true
    }

    /** Channel videos become library titles (US3); a TV registers with the file name or caption as title. */
    private fun startSync(current: TelegramSession, chatId: Long) {
        if (syncJob?.isActive == true) return
        // This account's token, fixed for this sync: switching profiles stops it, so no other account receives these titles.
        val syncToken = token ?: return
        val sync = TelegramLibrarySync(
            api = current.api,
            chatId = chatId,
            register = { video -> api.registerTelegramVideo(syncToken, video) },
            reconcile = { keys -> api.reconcileTelegramVideos(syncToken, keys) },
            onChanged = { onLibraryChanged() },
            hints = { found ->
                api.postTelegramHints(syncToken, found)
                PairLog.i("Telegram channel: ${found.size} TMDB reference(s) sent")
            },
        )
        syncJob = scope.launch {
            sync.watch(this)
            runCatching { sync.fullScan() }
                .onSuccess { PairLog.i("Telegram library scan: $it video(s)") }
                .onFailure { PairLog.e("Telegram library scan failed", it) }
        }
    }

    private var phoneLoginJob: Job? = null

    /** A household phone asks this TV to sign it in to Telegram; shown full screen until answered (review fix). */
    data class PhoneLoginPrompt(val requestId: String, val phoneName: String, internal val answer: kotlinx.coroutines.CompletableDeferred<Boolean>)

    private val _phoneLoginPrompt = MutableStateFlow<PhoneLoginPrompt?>(null)
    val phoneLoginPrompt: StateFlow<PhoneLoginPrompt?> = _phoneLoginPrompt.asStateFlow()

    /** The owner answered the prompt with the TV's own remote. */
    fun answerPhoneLogin(allow: Boolean) {
        _phoneLoginPrompt.value?.answer?.complete(allow)
    }

    /**
     * FR-023: a phone that cannot sign in by itself asks a Home TV that already holds a session to approve its QR
     * login. Only a Home TV is ever asked (the server refuses temporary TVs), and only while this one is signed in.
     */
    private fun startPhoneLoginWatch(current: TelegramSession) {
        if (phoneLoginJob?.isActive == true) return
        phoneLoginJob = scope.launch {
            while (true) {
                val currentToken = token
                if (currentToken != null) {
                    val pending = runCatching { api.pendingPhoneLogins(currentToken) }.getOrDefault(emptyList())
                    for (request in pending) {
                        // Approving gives that phone a full session on the owner's account, and the request
                        // only proves a household phone token asked. So the owner confirms on the TV itself.
                        val prompt = PhoneLoginPrompt(request.requestId, request.phoneName, kotlinx.coroutines.CompletableDeferred())
                        _phoneLoginPrompt.value = prompt
                        val allowed = kotlinx.coroutines.withTimeoutOrNull(request.expiresInMs.coerceIn(5_000, 60_000)) { prompt.answer.await() }
                        _phoneLoginPrompt.value = null
                        if (allowed != true) {
                            if (allowed == false) runCatching { api.postPhoneLoginResult(currentToken, request.requestId, "denied", null) }
                            continue // unanswered: the request expires on the server
                        }
                        // Still a Home TV right now? Trust can change while the prompt is up.
                        val stillHome = runCatching { api.telegramLink(currentToken) }.getOrNull()
                            ?.let { it.trustLevel == "home" && it.telegramDirect } == true
                        if (!stillHome) {
                            runCatching { api.postPhoneLoginResult(currentToken, request.requestId, "failed", "TV_NOT_HOME") }
                            continue
                        }
                        val outcome = current.approvePhoneLogin(request.loginLink, current.clientApiId)
                        val error = (outcome.exceptionOrNull() as? app.cablegram.telegram.TgException)?.name
                            ?.uppercase()?.replace(Regex("[^A-Z0-9_ ]"), " ")?.trim()?.take(80)?.ifBlank { "UNKNOWN" }
                        runCatching { api.postPhoneLoginResult(currentToken, request.requestId, if (outcome.isSuccess) "approved" else "failed", error) }
                        PairLog.i("Telegram phone login: ${if (outcome.isSuccess) "approved" else "failed $error"}")
                    }
                }
                kotlinx.coroutines.delay(PHONE_LOGIN_POLL_MS)
            }
        }
    }

    private var streamServer: TelegramStreamServer? = null

    /**
     * A local URL LibVLC can play for a catalog source `tg:<chat>:<message>` (spec 004 US4), or null
     * when this TV's Telegram isn't signed in or the message is gone.
     */
    suspend fun streamUrl(originIdentity: String): String? {
        val (chatId, messageId) = Regex("""^tg:(-?\d+):(\d+)$""").find(originIdentity)?.destructured
            ?.let { (c, m) -> c.toLong() to m.toLong() } ?: return null
        if (chatId != libraryChatId || sessionAccount != account) return null // only the open account's own channel (FR-005, CAB-66)
        val current = session?.takeIf { it.state.value is TelegramState.Ready } ?: return null
        val video = current.api.message(chatId, messageId)?.video ?: return null
        val server = synchronized(this) {
            streamServer ?: TelegramStreamServer(current.api).also { it.start(NANOHTTPD_SOCKET_READ_TIMEOUT, true); streamServer = it }
        }
        return server.register(video.file.id)
    }

    /**
     * The player closed: free what the stream stored (FR-007) and stop the server, so nothing listens on loopback
     * between plays. The next play starts a new one, on a new port with new stream ids.
     */
    fun releasePlayback() {
        val server = synchronized(this) { streamServer.also { streamServer = null } } ?: return
        scope.launch {
            server.releaseCurrent()
            server.stop()
        }
    }

    // Last in the class: wiping uses every property above, which must exist by then.
    init {
        // A temporary TV left alone for 12 hours forgets the Telegram data it holds (spec 004 US8).
        if (prefs.getBoolean(PREF_TEMPORARY, false) && System.currentTimeMillis() - prefs.getLong(PREF_ACTIVE, 0L) > IDLE_WIPE_MS) {
            PairLog.i("Temporary TV idle for 12 h: wiping local Telegram data")
            wipeLocalData()
        }
        moveSingleSession()
    }

    /**
     * Before #219 a TV held one session, in `telegram/db`, recorded as its owner account's. It becomes that account's
     * own, so the TV keeps streaming without signing in again. Without a recorded owner nobody can tell whose it is:
     * it is deleted, and the account signs this TV in again.
     */
    private fun moveSingleSession() {
        val single = TelegramDatabaseKey(context)
        if (single.hasLocalData()) {
            val owner = prefs.getString(PREF_OWNER, null)
            if (owner != null && single.moveTo(TelegramDatabaseKey(context, owner))) {
                PairLog.i("Telegram on TV: the single session became its owner account's")
            } else {
                PairLog.i("Telegram on TV: single session without an owner deleted")
                single.databaseDirectory.deleteRecursively()
                single.filesDirectory.deleteRecursively()
            }
        }
        prefs.edit().remove(PREF_OWNER).apply()
    }

    private companion object {
        /** The previous [TvTelegram] in this process releasing TDLib's database (see [close]). */
        @Volatile private var closing: Job? = null
        const val PREF_TEMPORARY = "temporary"
        const val PREF_ACTIVE = "last_active"
        const val PREF_VIA_PHONE = "telegram_via_phone"
        /** Before #219: the TV account (pairing session) the TV's single Telegram session belonged to (CAB-37). */
        const val PREF_OWNER = "telegram_owner_account"
        /** Every account's downloaded Telegram pieces together, so an 8 GB TV keeps room (#219). */
        const val FILES_CAP_BYTES = 1_000_000_000L
        /** Logging a session out gives up after this; its folder is deleted anyway. */
        const val LOGOUT_MS = 15_000L
        const val PHONE_LOGIN_POLL_MS = 4_000L
        /** Polled only while a phone prompt is open, so the TV picks up the password within a second (CAB-73). */
        const val PASSWORD_POLL_MS = 1_000L
        /** Before signing in, a password from the phone also waits for the phone to approve this TV. */
        const val PASSWORD_OUTCOME_MS = 90_000L
        /** The server keeps a password request open for 5 minutes; stop polling a little before. */
        const val PASSWORD_REQUEST_MS = 285_000L
        const val IDLE_WIPE_MS = 12L * 60 * 60 * 1000
        /** NanoHTTPD's default socket timeout; the player may pause for a while between reads. */
        const val NANOHTTPD_SOCKET_READ_TIMEOUT = 5 * 60 * 1000
    }
}
