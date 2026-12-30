package app.cablegram

import app.cablegram.diagnostics.SentryScrubber
import android.app.Application
import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import app.cablegram.data.AccountCredential
import app.cablegram.data.ApiException
import app.cablegram.data.AuthStore
import app.cablegram.data.DeviceSession
import app.cablegram.data.TvAccountDeletion
import app.cablegram.data.CablegramApi
import app.cablegram.data.LibraryAds
import app.cablegram.data.PairLog
import app.cablegram.data.PlaybackResponse
import app.cablegram.data.Profile
import app.cablegram.data.Video
import app.cablegram.data.ProgressQueue
import app.cablegram.data.ServerClock
import app.cablegram.data.flushProgress
import app.cablegram.data.localIpv4
import app.cablegram.data.localIpv4Addresses
import app.cablegram.data.demoLibraryVideos
import app.cablegram.data.demoPlaybackUrl
import app.cablegram.data.extractHouseholdIdFromToken
import app.cablegram.data.extractUserIdFromToken
import app.cablegram.data.getRandomLoadingVideoUrl
import app.cablegram.data.getRandomOpeningVideoUrl
import app.cablegram.data.findRemoteTitle
import app.cablegram.data.hasCompletedIngest
import app.cablegram.data.isDemoVideoId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.jsonPrimitive
import app.cablegram.data.CommandJournal
import app.cablegram.data.CommandDelivery
import app.cablegram.data.TvCommand
import app.cablegram.data.validationError
import app.cablegram.cast.CastLaunch
import app.cablegram.cast.CastTitleHold
import app.cablegram.cast.castSignalWaitMs
import app.cablegram.cast.CablegramApplication
import app.cablegram.player.PlayerEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** How long the waiting clip fades before the player replaces it. */

sealed interface ScreenState {
    data object Loading : ScreenState
    data class Pairing(val session: DeviceSession, val nameRequired: Boolean = false) : ScreenState
    data class ProfilePicker(
        val profiles: List<Profile>,
        val pending: Boolean = false,
        val message: String? = null,
        /** R-4: profile awaiting PIN entry before it can be opened. */
        val pinPromptFor: Profile? = null,
        val pinError: String? = null,
        val pinDigits: Int = 0,
        /** Profile lock: this profile opens once a household phone allows it. */
        val awaitingPhoneFor: Profile? = null,
    ) : ScreenState
    data class SessionActions(val profiles: List<Profile>, val message: String? = null) : ScreenState
    data object Library : ScreenState
    data class Resolving(
        val video: Video,
        val converting: Boolean = false,
        val loadingVideoUrl: String? = null,
        val prepareProgress: Int? = null,
        val prepareStage: String? = null,
        val prepareLabel: String? = null,
        /** T075: private playback is waiting for phone approval — show the permit panel. */
        val awaitingApproval: Boolean = false,
        val signatureAttemptId: String? = null,
        /** The title is ready and starts within [SignaturePlaybackGate.MINIMUM_MS]; OK starts it now. */
        val readyToStart: Boolean = false,
        /** The clip is fading out just before the player replaces it. */
    ) : ScreenState
    data class Player(val video: Video, val playback: PlaybackResponse) : ScreenState
    /** A Telegram title was opened while this TV still waits for the Telegram two-step password. */
    data class TelegramPassword(val video: Video) : ScreenState
    data class Error(
        val title: String,
        val message: String,
        val canSignOut: Boolean = false,
        val removableVideo: Video? = null,
        val convertibleVideo: Video? = null,
        /** Offers "Back to library" (and makes the Back key return there instead of leaving the app). */
        val canGoBack: Boolean = false,
        val primaryActionLabel: String? = null,
        val onPrimaryAction: (() -> Unit)? = null,
        val secondaryActionLabel: String? = null,
        val onSecondaryAction: (() -> Unit)? = null,
    ) : ScreenState
}

internal fun ScreenState.acceptsCommandPolling(): Boolean =
    this is ScreenState.Library ||
        this is ScreenState.ProfilePicker ||
        this is ScreenState.Resolving ||
        this is ScreenState.Player

class CablegramViewModel @JvmOverloads constructor(
    application: Application,
    private val signatureUrl: () -> String = ::getRandomLoadingVideoUrl,
    private val openingUrl: () -> String = ::getRandomOpeningVideoUrl,
) : AndroidViewModel(application) {
    private val supportedLanguages: Set<String> by lazy {
        getApplication<Application>().resources.getStringArray(R.array.ui_languages).toSet()
    }
    /** One configuration context per language; TvTelegram also reads it from background threads. */
    @Volatile private var uiCache: Pair<String, android.content.res.Resources>? = null

    private fun uiResources(): android.content.res.Resources {
        val language = uiLanguage
        uiCache?.let { (cached, resources) -> if (cached == language) return resources }
        val app = getApplication<Application>()
        val configuration = android.content.res.Configuration(app.resources.configuration).apply {
            setLocales(android.os.LocaleList.forLanguageTags(language))
        }
        return app.createConfigurationContext(configuration).resources.also { uiCache = language to it }
    }

    private fun uiText(id: Int, vararg args: Any?): String = uiResources().getString(id, *args)
    private val authStore = AuthStore(application)
    private val api = CablegramApi(lanStream = ::lanStreamUrl, serverUrl = { authStore.serverUrl })
    /** Spec 004: this TV's Telegram session, approved by the household phone. */
    val telegram = TvTelegram(application, api, onLibraryChanged = { refreshLibrary() },
        resources = { runCatching { uiResources() }.getOrElse { application.resources } })

    /** #245: library channel photos used as posters, loaded through this TV's own Telegram (see [ChannelPosterCache]). */
    private val channelPosters = app.cablegram.data.ChannelPosterCache(
        dir = java.io.File(application.cacheDir, "channel-posters"),
        scope = viewModelScope,
        load = { telegram.channelPosterPhoto(it) },
        onLoaded = { itemId, uri -> viewModelScope.launch { showChannelPoster(itemId, uri) } },
    ).also { cache -> api.channelPoster = cache::posterUri }

    /** A photo that finished loading replaces that title's poster at once; an unchanged catalog (304) is not rebuilt. */
    private fun showChannelPoster(itemId: String, uri: String) {
        if (cachedVideos.none { it.id == itemId }) return
        cachedVideos = cachedVideos.map { if (it.id == itemId && !it.isPrivate) it.copy(posterUrl = uri) else it }
        libraryVideos = libraryVideos.map { if (it.id == itemId && !it.isPrivate) it.copy(posterUrl = uri) else it }
    }

    val serverUrl: String get() = authStore.serverUrl
    val usesDefaultServer: Boolean get() = authStore.usesDefaultServer
    var serverCapabilities by mutableStateOf<app.cablegram.data.ServerCapabilities?>(null)
        private set

    fun setServerUrl(url: String) {
        val normalized = app.cablegram.data.normalizeServerUrl(url) ?: return
        if (authStore.serverUrl == normalized) return
        authStore.serverUrl = normalized
        resetForServerChange()
    }

    /** "Use your own server": whether [address] answers like a Cablegram server, without switching yet. */
    suspend fun checkOwnServer(address: String) = app.cablegram.data.probeServer(address)

    fun returnToCablegram() {
        if (authStore.usesDefaultServer) return
        authStore.serverUrl = app.cablegram.BuildConfig.API_BASE_URL
        resetForServerChange()
    }

    private fun resetForServerChange() {
        pairingJob?.cancel()
        refreshJob?.cancel()
        librarySyncJob?.cancel()
        telegram.wipeLocalData()
        screen = ScreenState.Loading
        token = null
        sessionId = null
        accountCredentials = emptyList()
        cachedVideos = emptyList()
        profiles = emptyList()
        activeProfileId = null
        fetchServerCapabilities()
        viewModelScope.launch {
            createPairingSession()
        }
    }

    private fun fetchServerCapabilities() {
        viewModelScope.launch {
            val caps = api.getServerCapabilities()
            serverCapabilities = caps
            app.cablegram.data.SignatureClips.enabled = if (caps != null) caps.edition == "hosted" else authStore.usesDefaultServer
        }
    }

    /** A phone just paired this TV: the library opens with a one-time "This TV is connected" card. */
    var connectedWelcome by mutableStateOf(false)
        private set

    fun dismissConnectedWelcome() { connectedWelcome = false }
    init {
        // CAB-67: checked once a minute; only a shared TV with an open profile is affected.
        viewModelScope.launch {
            while (isActive) {
                delay(60_000)
                closeIdleSharedProfile()
            }
        }
        // Spec 004 US8: at a temporary TV's end time, drop everything Telegram-related that was stored here.
        app.cablegram.data.onDeviceExpired = { telegram.wipeLocalData() }
    }
    private val lanPrefs = application.getSharedPreferences("cablegram_lan", Context.MODE_PRIVATE)
    private val progressQueue = ProgressQueue(application)
    init {
        // Progress is stamped in server time; keep the learned correction across app restarts (CAB-23).
        ServerClock.attachTo(application)
    }
    private var flushJob: Job? = null
    private var token: String? = null
    private var pairingJob: Job? = null
    private var refreshJob: Job? = null
    private var librarySyncJob: Job? = null
    private var pinPrompt: String? = null
    /** The profile request waiting for a phone (profile lock), and the token that made it. */
    private var profileSwitchJob: Job? = null
    private var waitingSwitch: Pair<String, String>? = null
    private val unlockedProfileIds = mutableMapOf<String, Boolean>()
    private var commandJob: Job? = null
    private val commandJournal = CommandJournal(
        lanPrefs.getString("command_journal_v2", null),
        save = { lanPrefs.edit().putString("command_journal_v2", it).apply() },
        // A commit without changes waits for the writes queued before it. Off the main thread: a slow disk would
        // otherwise freeze the picture, which is drawn there.
        flush = { withContext(Dispatchers.IO) { check(lanPrefs.edit().commit()) { "Cannot persist command result" } } },
    )
    private val commandDelivery = CommandDelivery(viewModelScope, api.commandTransport(), commandJournal, ::handleCommand,
        onChanged = ::handleServerChange)
    /** Live sync: a hint wakes the library sync loop (or the profile-switch wait) instead of waiting out its delay. */
    private val libraryWake = Channel<Unit>(Channel.CONFLATED)
    private val switchWake = Channel<Unit>(Channel.CONFLATED)
    private var remoteTitleCommand by mutableStateOf<Pair<String, String>?>(null)
    val pendingRemoteTitleId: String? get() = remoteTitleCommand?.first
    private var playbackJob: Job? = null
    private val signatureGate = SignaturePlaybackGate()
    private var signatureAttemptId: String? = null
    /** The clip of the current wait: the player keeps showing it while a slow source opens. */
    var waitingClipUrl: String? = null
        private set
    private var releaseJob: Job? = null
    private var readyPlayer: Pair<String, ScreenState.Player>? = null
    private var lastPlayerPosition: Pair<String, Int>? = null
    /** The player's last report with its duration, to show the new resume point when the player closes (#254). */
    private var lastPlayerReport: Triple<String, Int, Int?>? = null
    data class OpeningSignature(val id: String, val url: String)
    var openingSignature by mutableStateOf<OpeningSignature?>(null)
        private set

    fun showOpeningSignature() {
        (screen as? ScreenState.Player)?.let { player ->
            lastPlayerPosition?.takeIf { it.first == player.video.id }?.let { position ->
                screen = player.copy(playback = player.playback.copy(resumePositionSeconds = position.second))
            }
        }
        openingSignature = OpeningSignature(java.util.UUID.randomUUID().toString(), openingUrl())
    }

    fun finishOpeningSignature(id: String) {
        if (openingSignature?.id == id) openingSignature = null
    }

    private fun beginSignature(video: Video, url: String, converting: Boolean = false, holdForClip: Boolean = true): String {
        val id = java.util.UUID.randomUUID().toString()
        releaseJob?.cancel(); readyPlayer = null
        signatureAttemptId = id
        waitingClipUrl = url
        signatureGate.begin(id, holdForClip)
        screen = ScreenState.Resolving(video, converting = converting, loadingVideoUrl = url, signatureAttemptId = id)
        return id
    }

    /** The waiting clip is on screen; from here a slow title gives it a short minimum, never a whole cycle. */
    fun signatureClipStarted(id: String?) {
        if (id != null) signatureGate.clipStarted(id)
    }

    /** OK on the ready screen: skip the rest of the clip. */
    fun startReadyPlaybackNow(id: String?) {
        val (readyId, player) = readyPlayer ?: return
        if (readyId != id || !signatureGate.isCurrent(readyId)) return
        releaseJob?.cancel(); readyPlayer = null
        screen = player
    }

    private fun presentReadyPlayback(player: ScreenState.Player, id: String) {
        val wait = signatureGate.delayFor(id) ?: return
        readyPlayer = id to player
        releaseJob?.cancel()
        releaseJob = viewModelScope.launch {
            val resolving = (screen as? ScreenState.Resolving)?.takeIf { it.signatureAttemptId == id }
            if (resolving != null && wait > 0) {
                screen = resolving.copy(video = player.video, awaitingApproval = false, readyToStart = true,
                    prepareLabel = uiText(R.string.ui_your_video_is_ready_4f9fb5))
                delay(wait)
            }
            if (!signatureGate.isCurrent(id) || readyPlayer?.first != id) return@launch
            if (!signatureGate.isCurrent(id) || readyPlayer?.first != id) return@launch
            readyPlayer = null
            screen = player
        }
    }

    private var cachedVideos: List<Video> = emptyList()
    private var profiles by mutableStateOf<List<Profile>>(emptyList())
    private var activeProfileId: String? = null
    private val profileAccounts = mutableMapOf<String, AccountCredential>()
    private var failedPlaybackVideo: Video? = null
    private val playerCommands = app.cablegram.data.PendingCommands()
    private val navCommands = app.cablegram.data.PendingCommands()
    val pendingPlayerCommand get() = playerCommands.first
    val pendingNavCommand get() = navCommands.first
    var subtitleRefreshVersion by mutableStateOf(0)
        private set
    private var sessionId: String? = null
    private val castHold = CastTitleHold()
    private val playbackReporter = app.cablegram.data.PlaybackStateReporter(viewModelScope, { report ->
        token?.let { api.reportPlayback(report, it) }
    })

    /** The title on screen, or null once the player has closed (late events from a closing player are ignored). */
    private fun playingVideo(videoId: String) =
        (screen as? ScreenState.Player)?.video?.takeIf { it.id == videoId && !isDemoMode && !isDemoVideoId(videoId) }
    private val castArrivals = mutableMapOf<String, Pair<TvCommand, AccountCredential>>()
    private val castArrivalJobs = mutableMapOf<String, Job>()
    private val castApp get() = getApplication<Application>() as? CablegramApplication
    private val castLaunchHandler: (CastLaunch) -> Unit = ::onCastLaunch
    var pendingCastLaunch by mutableStateOf<CastLaunch?>(null)
        private set
    var castPickerBanner by mutableStateOf<String?>(null)
        private set

    fun attachCastReceiver() {
        castApp?.bindLaunchHandler(castLaunchHandler)
        castApp?.mediaSession?.onControl = { action, seek ->
            if (screen is ScreenState.Player) playerCommands.add(TvCommand(
                id = "cast:${java.util.UUID.randomUUID()}", command = action,
                payload = if (action == "seek") buildJsonObject { put("seconds", 0) } else emptyMap(),
                expiresAtMs = System.currentTimeMillis() + 30_000, localSeekToMs = seek,
            ))
        }
    }

    /** Read identity only from a token already stored by this TV, never from incoming Cast data. */
    /** This TV's id in the active Cablegram account: how a phone addresses it (the proxy QR carries it). */
    fun ownDeviceId(): String? = deviceIdOf(token)

    private fun deviceIdOf(accountToken: String?): String? = runCatching {
        val payload = java.util.Base64.getUrlDecoder().decode(accountToken?.split('.')?.getOrNull(1) ?: return null)
        (Json.parseToJsonElement(String(payload, Charsets.UTF_8)) as JsonObject)["device_id"]?.jsonPrimitive?.content
    }.getOrNull()

    fun onCastLaunch(commandId: String, targetDeviceId: String) = onCastLaunch(CastLaunch(commandId, targetDeviceId))

    private fun onCastLaunch(launch: CastLaunch) {
        viewModelScope.launch {
            val accounts = authStore.getAccounts()
            val ownIds = accounts.mapNotNull { deviceIdOf(it.token) }.toSet()
            val ownId = deviceIdOf(token) ?: ownIds.firstOrNull()
            if (!castHold.signal(launch, ownIds)) {
                castApp?.mediaSession?.identify(ownId, "wrong_tv")
                return@launch
            }
            pendingCastLaunch = launch
            castApp?.mediaSession?.identify(launch.targetDeviceId)
            commandDelivery.setAccounts(if (screen is ScreenState.ProfilePicker) accounts
                else accounts.filter { it.token == token })
            castArrivals.remove(launch.commandId)?.let { (command, account) ->
                castArrivalJobs.remove(command.id)?.cancel()
                handleCommand(command, account)
            }
            commandDelivery.pollNow()
        }
    }

    fun leaveCastPicker() {
        castHold.clear()?.let { finishCommand(it.id, "superseded") }
        pendingCastLaunch = null
        castPickerBanner = null
        castArrivals.keys.toList().forEach { finishCommand(it, "superseded") }
    }

    fun castPlayerEvent(event: PlayerEvent, positionMs: Long, durationMs: Long?) {
        castApp?.mediaSession?.onPlayerEvent(event, positionMs, durationMs)
        val video = (screen as? ScreenState.Player)?.video?.let { playingVideo(it.id) } ?: return
        when (event) {
            is PlayerEvent.IsPlayingChanged ->
                if (event.isPlaying) playbackReporter.playing(video.id, video.originIdentity, positionMs)
                else playbackReporter.paused(video.id, video.originIdentity, positionMs)
            PlayerEvent.Ended, is PlayerEvent.Fatal -> playbackReporter.stopped()
            else -> Unit
        }
    }

    private fun resumeCastTitle() {
        val command = castHold.command ?: return
        val video = findRemoteTitle(cachedVideos, command.payload["videoId"]?.jsonPrimitive?.content)
        val reason = castHold.select(video != null, System.currentTimeMillis(), deviceIdOf(token))
        castHold.clear()
        pendingCastLaunch = null
        castPickerBanner = null
        if (reason != null) finishCommand(command.id, reason)
        else startRemoteTitle(command, checkNotNull(video))
    }

    var isDemoMode by mutableStateOf(false)
        private set
    /** Store review: the address to sign in as, while the server offers "Sign in with a code". */
    var tvReviewerEmail by mutableStateOf<String?>(null)
        private set
    var telegramBotUsername by mutableStateOf<String?>(null)
        private set
    var standaloneTgState by mutableStateOf<app.cablegram.ui.StandaloneSignInState?>(null)
        private set
    var awaitingBotBlocked by mutableStateOf(false)
        private set
    var awaitingTelegramOnly by mutableStateOf(false)
        private set
    var awaitingBotLinked by mutableStateOf(false)
        private set

    private var standaloneJob: kotlinx.coroutines.Job? = null
    private var standaloneApi: app.cablegram.telegram.TelegramApi? = null
    private var standaloneSession: DeviceSession? = null
    private var standaloneStart: app.cablegram.data.TelegramStartResult? = null

    private var standaloneClientJob: kotlinx.coroutines.Job? = null

    fun startStandaloneTelegramSignIn(session: DeviceSession) {
        standaloneSession = session
        standaloneTgState = app.cablegram.ui.StandaloneSignInState(step = app.cablegram.ui.StandaloneStep.Consent)
        standaloneJob?.cancel()
        standaloneJob = viewModelScope.launch {
            // Shown on the consent screen and sent with the start request, so both name the same versions.
            val versions = runCatching { api.legalVersions() }.getOrNull()
            if (versions != null) {
                standaloneTgState = standaloneTgState?.copy(termsVersion = versions.first, privacyVersion = versions.second)
            }
        }
    }

    fun cancelStandaloneSignIn() {
        standaloneJob?.cancel()
        standaloneJob = null
        standaloneClientJob?.cancel()
        standaloneClientJob = null
        val apiToClose = standaloneApi
        standaloneApi = null
        viewModelScope.launch {
            // Log out too, so a session cancelled after Telegram accepted it doesn't stay in the person's devices.
            if (apiToClose != null) {
                runCatching { apiToClose.logOut() }
                runCatching { apiToClose.close() }
            }
            withContext(Dispatchers.IO) { app.cablegram.telegram.TelegramDatabaseKey(getApplication()).wipeStandalone() }
        }
        standaloneTgState = null
    }

    fun confirmStandaloneConsent() {
        val session = standaloneSession ?: return
        val consent = standaloneTgState ?: return
        standaloneJob?.cancel()
        standaloneJob = viewModelScope.launch {
            try {
                val (termsVer, privacyVer) = if (consent.termsVersion != null && consent.privacyVersion != null) {
                    consent.termsVersion to consent.privacyVersion
                } else {
                    api.legalVersions()
                }
                val start = api.telegramStart(session, termsVer, privacyVer)
                standaloneStart = start
                // A leftover from an attempt that never finished must not sign this one in.
                withContext(Dispatchers.IO) { app.cablegram.telegram.TelegramDatabaseKey(getApplication()).wipeStandalone() }
                standaloneTgState = app.cablegram.ui.StandaloneSignInState(step = app.cablegram.ui.StandaloneStep.Qr)
                launchStandaloneClient(session, start, qr = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("CablegramTgSignIn", "Telegram sign-in start failed", e)
                standaloneTgState = standaloneTgState?.copy(errorText = uiText(R.string.tg_sign_in_failed))
            }
        }
    }

    /**
     * Starts a fresh TDLib client for the sign-in. TDLib only accepts a phone number while it waits for one, not while
     * it waits for the QR code to be scanned, so switching between QR and phone number closes the client and starts
     * a new one in the other mode.
     */
    private suspend fun launchStandaloneClient(
        session: DeviceSession,
        start: app.cablegram.data.TelegramStartResult,
        qr: Boolean,
    ) {
        standaloneClientJob?.cancel()
        standaloneApi?.let { previous ->
            standaloneApi = null
            runCatching { previous.close() }
        }
        val keys = app.cablegram.telegram.TelegramDatabaseKey(getApplication())
        // TDLib keeps a QR sign-in that is waiting to be scanned in its database, and only takes a phone number
        // in a fresh one: every switch between QR and phone number starts from an empty database.
        withContext(Dispatchers.IO) { keys.wipeStandalone() }
        val tg = app.cablegram.telegram.TdlibTelegramApi()
        standaloneApi = tg
        standaloneClientJob = viewModelScope.launch {
            try {
                val collector = launch {
                    tg.authStates.collect { st ->
                        when (st) {
                            is app.cablegram.telegram.TgAuthState.WaitOtherDevice -> {
                                standaloneTgState = standaloneTgState?.copy(qrLink = st.link, errorText = null)
                            }
                            is app.cablegram.telegram.TgAuthState.WaitPhoneNumber -> {
                                standaloneTgState = standaloneTgState?.copy(phoneReady = true)
                            }
                            is app.cablegram.telegram.TgAuthState.WaitCode -> {
                                standaloneTgState = standaloneTgState?.copy(step = app.cablegram.ui.StandaloneStep.Code, errorText = null)
                            }
                            is app.cablegram.telegram.TgAuthState.WaitPassword -> {
                                standaloneTgState = standaloneTgState?.copy(step = app.cablegram.ui.StandaloneStep.Password, errorText = null)
                            }
                            is app.cablegram.telegram.TgAuthState.Ready -> {
                                finishStandaloneSignIn(tg, session, start)
                            }
                            else -> Unit
                        }
                    }
                }
                tg.start(
                    app.cablegram.telegram.TgParameters(
                        databaseDirectory = keys.standaloneDatabaseDirectory.path,
                        filesDirectory = keys.standaloneFilesDirectory.path,
                        databaseKey = keys.databaseKey(),
                        apiId = start.apiId,
                        apiHash = start.apiHash,
                        deviceModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim(),
                        systemVersion = "Android TV ${android.os.Build.VERSION.RELEASE}",
                        applicationVersion = app.cablegram.BuildConfig.VERSION_NAME,
                    ),
                )
                if (qr) tg.requestQrLogin()
                collector.join()
            } catch (e: CancellationException) {
                throw e
            } catch (e: app.cablegram.telegram.TgException) {
                val (msg, _) = app.cablegram.ui.mapStandaloneTgError(e, 3, uiResources())
                standaloneTgState = standaloneTgState?.copy(errorText = msg)
            } catch (e: Exception) {
                android.util.Log.w("CablegramTgSignIn", "Telegram client failed", e)
                standaloneTgState = standaloneTgState?.copy(errorText = uiText(R.string.tg_sign_in_failed))
            }
        }
    }

    fun switchToStandalonePhone() {
        val session = standaloneSession ?: return
        val start = standaloneStart ?: return
        standaloneTgState = standaloneTgState?.copy(
            step = app.cablegram.ui.StandaloneStep.Phone,
            qrLink = null,
            phoneReady = false,
            errorText = null,
        )
        standaloneJob?.cancel()
        standaloneJob = viewModelScope.launch { launchStandaloneClient(session, start, qr = false) }
    }

    /** Back from the phone number returns to the QR code; from the code or password it starts the phone number again. */
    fun backFromStandalonePhone() {
        val st = standaloneTgState ?: return
        val session = standaloneSession ?: return
        val start = standaloneStart ?: return
        when (st.step) {
            app.cablegram.ui.StandaloneStep.Phone -> {
                standaloneTgState = st.copy(step = app.cablegram.ui.StandaloneStep.Qr, qrLink = null, phoneReady = false, errorText = null)
                standaloneJob?.cancel()
                standaloneJob = viewModelScope.launch { launchStandaloneClient(session, start, qr = true) }
            }
            app.cablegram.ui.StandaloneStep.Code, app.cablegram.ui.StandaloneStep.Password -> switchToStandalonePhone()
            else -> cancelStandaloneSignIn()
        }
    }

    fun appendStandaloneDigit(d: Char) {
        val st = standaloneTgState ?: return
        standaloneTgState = when (st.step) {
            app.cablegram.ui.StandaloneStep.Phone -> st.copy(phone = st.phone + d)
            app.cablegram.ui.StandaloneStep.Code -> st.copy(code = st.code + d)
            else -> st
        }
    }

    fun deleteStandaloneDigit() {
        val st = standaloneTgState ?: return
        standaloneTgState = when (st.step) {
            app.cablegram.ui.StandaloneStep.Phone -> if (st.phone.length > 1) st.copy(phone = st.phone.dropLast(1)) else st
            app.cablegram.ui.StandaloneStep.Code -> if (st.code.isNotEmpty()) st.copy(code = st.code.dropLast(1)) else st
            else -> st
        }
    }

    fun submitStandalonePhoneOrCode() {
        val st = standaloneTgState ?: return
        val tg = standaloneApi ?: return
        if (st.step == app.cablegram.ui.StandaloneStep.Phone && (!st.phoneReady || st.phone.length < 5)) return
        viewModelScope.launch {
            try {
                if (st.step == app.cablegram.ui.StandaloneStep.Phone) {
                    tg.setPhoneNumber(st.phone)
                } else if (st.step == app.cablegram.ui.StandaloneStep.Code) {
                    tg.checkCode(st.code)
                }
            } catch (e: app.cablegram.telegram.TgException) {
                val (msg, _) = app.cablegram.ui.mapStandaloneTgError(e, st.passwordTriesLeft, uiResources())
                standaloneTgState = standaloneTgState?.copy(errorText = msg)
            }
        }
    }

    fun submitStandalonePassword(password: String) {
        val st = standaloneTgState ?: return
        val tg = standaloneApi ?: return
        viewModelScope.launch {
            try {
                tg.checkPassword(password)
            } catch (e: app.cablegram.telegram.TgException) {
                val (msg, fatal) = app.cablegram.ui.mapStandaloneTgError(e, st.passwordTriesLeft, uiResources())
                if (fatal) {
                    cancelStandaloneSignIn()
                } else {
                    standaloneTgState = standaloneTgState?.copy(
                        passwordTriesLeft = (st.passwordTriesLeft - 1).coerceAtLeast(0),
                        errorText = msg,
                    )
                }
            }
        }
    }

    private suspend fun finishStandaloneSignIn(
        tg: app.cablegram.telegram.TelegramApi,
        session: DeviceSession,
        start: app.cablegram.data.TelegramStartResult,
    ) {
        standaloneTgState = standaloneTgState?.copy(step = app.cablegram.ui.StandaloneStep.BotCompleting, errorText = null)
        val selfUser = tg.me()
        tg.sendBotStartMessage(start.botUsername, start.startParam)
        // Until Cablegram confirms, this Telegram session belongs to nobody on this TV: on any failure it is
        // logged out and deleted, so it never lingers in the person's Telegram devices.
        suspend fun discardTelegram() {
            standaloneApi = null
            runCatching { tg.logOut() }
            runCatching { tg.close() }
            withContext(Dispatchers.IO) { app.cablegram.telegram.TelegramDatabaseKey(getApplication()).wipeStandalone() }
        }

        var deadline = System.currentTimeMillis() + 30_000L
        while (System.currentTimeMillis() < deadline) {
            val state = runCatching { api.telegramStartState(start.id, session.pairingToken) }.getOrNull()
            if (state == "choosing" && standaloneTgState?.choosingAccount != true) {
                // Several accounts use this Telegram: give the person time to pick one in the bot.
                standaloneTgState = standaloneTgState?.copy(choosingAccount = true)
                deadline = System.currentTimeMillis() + 5 * 60_000L
            }
            if (state == "expired") break
            if (state == "ambiguous") {
                standaloneTgState = standaloneTgState?.copy(
                    step = app.cablegram.ui.StandaloneStep.Error,
                    errorText = uiText(R.string.tg_ambiguous),
                )
                discardTelegram()
                return
            }
            val poll = runCatching { api.getPairingStatus(session.sessionId, session.pairingToken) }.getOrNull()
            if (poll?.status == "paired" && poll.token != null) {
                val me = runCatching { api.meOverview(poll.token) }.getOrNull()
                if (me?.telegramUserId != selfUser.id.toString()) {
                    runCatching { api.revokeSelf(poll.token) }
                    standaloneTgState = standaloneTgState?.copy(
                        step = app.cablegram.ui.StandaloneStep.Error,
                        errorText = uiText(R.string.tg_other_account),
                    )
                    discardTelegram()
                    return
                }
                // The session becomes this account's Telegram on this TV; other accounts keep their own (#219).
                standaloneApi = null
                runCatching { tg.close() }
                val adopted = withContext(Dispatchers.IO) { telegram.adoptStandaloneSession(session.sessionId) }
                if (!adopted) withContext(Dispatchers.IO) { app.cablegram.telegram.TelegramDatabaseKey(getApplication()).wipeStandalone() }
                standaloneTgState = null
                pairingJob?.cancel()
                val pairedAccount = AccountCredential(
                    sessionId = session.sessionId,
                    token = poll.token,
                    userId = extractUserIdFromToken(poll.token),
                    lanCapability = poll.lanCapability?.takeIf { it.isNotBlank() },
                )
                replaceSameHousehold(pairedAccount)
                authStore.saveAccount(pairedAccount)
                accountCredentials = authStore.getAccounts()
                connectedWelcome = true
                token = poll.token
                sessionId = session.sessionId
                loadProfiles()
                return
            }
            delay(1500)
        }
        standaloneTgState = standaloneTgState?.copy(
            step = app.cablegram.ui.StandaloneStep.Error,
            errorText = uiText(R.string.tg_bot_timeout),
        )
        discardTelegram()
    }

    fun hasTelegramSession(): Boolean = telegram.hasActiveSession()

    /** Asks Cablegram again for this account's Telegram link: the phone may have just connected Telegram. */
    fun recheckTelegramLink() {
        val currentToken = token ?: return
        telegram.sync(currentToken, sessionId)
    }

    fun discoveryGraphForCurrentAccount(): app.cablegram.discovery.DiscoveryGraph? {
        val acc = sessionId ?: return null
        return telegram.discoveryGraph(acc)
    }

    suspend fun onFirstTvDiscoveryConsent() {
        val currentToken = token ?: return
        runCatching { api.setTelegramSection(currentToken, true) }
        val me = runCatching { api.meOverview(currentToken) }.getOrNull()
        if (me?.telegramBotLinked != true) {
            runCatching {
                val link = api.telegramBotLinkStart(currentToken)
                telegram.sendBotStart(link.botUsername, link.startParam)
            }
        }
    }

    fun askTelegramAgain(profile: Profile) {
        val currentToken = token ?: return
        viewModelScope.launch {
            runCatching {
                val link = api.telegramBotLinkStart(currentToken)
                telegram.sendBotStart(link.botUsername, link.startParam, unblock = true)
            }
            awaitingBotBlocked = false
            chooseProfile(profile)
        }
    }

    fun toggleDeviceProfileLock() {
        val currentToken = token ?: return
        val profile = activeProfileId?.let { id -> (screen as? ScreenState.ProfilePicker)?.profiles?.firstOrNull { it.id == id } } ?: return
        viewModelScope.launch {
            val me = runCatching { api.meOverview(currentToken) }.getOrNull() ?: return@launch
            if (me.profileLockDisabled) {
                runCatching { api.setDeviceProfileLock(currentToken, on = true) }
            } else {
                val sw = runCatching { api.requestProfileSwitch(profile.id, deviceName(), currentToken) }.getOrNull() ?: return@launch
                if (sw.status == "approved") {
                    runCatching { api.setDeviceProfileLock(currentToken, on = false, switchRequestId = sw.requestId) }
                } else {
                    repeat(60) {
                        delay(2000)
                        val st = runCatching { api.getProfileSwitchRequest(sw.requestId, currentToken).status }.getOrNull()
                        if (st == "approved") {
                            runCatching { api.setDeviceProfileLock(currentToken, on = false, switchRequestId = sw.requestId) }
                            return@launch
                        }
                        if (st == "denied" || st == "expired") return@launch
                    }
                }
            }
        }
    }

    /** True when the open account has no email (made with Telegram on a TV): it can be deleted from here, in Telegram. */
    var telegramOnlyAccount by mutableStateOf(false)
        private set
    /** Deleting the open account, confirmed with Delete account in the Cablegram bot; null when not deleting. */
    var accountDeletion by mutableStateOf<TvAccountDeletion?>(null)
        private set
    private var accountDeletionJob: Job? = null
    /** The account was just deleted: the pairing screen says so, until the TV is paired again. */
    var accountWasDeleted by mutableStateOf(false)
        private set

    /**
     * Delete an account without an email (store rules want deletion in the app). This TV's own Telegram session presses
     * Start in the Cablegram bot; the bot then asks the owner Delete account / Cancel. The screen also shows the bot link
     * as a QR code, for when this TV holds no Telegram session. Waits up to 5 minutes, then gives up.
     */
    fun deleteTelegramOnlyAccount() {
        val currentToken = token ?: return
        val acc = sessionId ?: return
        if (accountDeletion is TvAccountDeletion.Waiting) return
        accountDeletionJob?.cancel()
        accountDeletionJob = viewModelScope.launch {
            val del = runCatching { api.deleteAccountTelegramStart(currentToken) }.getOrNull()
            if (del == null) {
                accountDeletion = TvAccountDeletion.Failed
                return@launch
            }
            val link = "https://t.me/${del.botUsername}?start=${del.startParam}"
            accountDeletion = TvAccountDeletion.Waiting(link)
            // Without a Telegram session on this TV nothing reaches the bot: the screen then asks for the QR code instead.
            val sent = runCatching { telegram.sendBotStart(del.botUsername, del.startParam) }.getOrDefault(false)
            if (sent) accountDeletion = TvAccountDeletion.Waiting(link, sentByTv = true)
            repeat(150) {
                delay(2000)
                when (runCatching { api.deleteAccountTelegramStatus(del.id, del.pollToken) }.getOrNull()) {
                    "deleted" -> {
                        accountDeletion = null
                        // With other accounts on this TV it goes on with those, without a pairing screen.
                        accountWasDeleted = !sharedTv
                        telegram.wipeDiscovery(acc)
                        unpairFromHere()
                        return@launch
                    }
                    "cancelled" -> {
                        accountDeletion = TvAccountDeletion.Cancelled
                        return@launch
                    }
                    "expired" -> {
                        accountDeletion = TvAccountDeletion.Failed
                        return@launch
                    }
                }
            }
            accountDeletion = TvAccountDeletion.Failed
        }
    }

    fun cancelAccountDeletion() {
        accountDeletionJob?.cancel()
        accountDeletion = null
    }

    /** Null when the code was accepted (polling then finishes the pairing), otherwise what to tell the reviewer. */
    suspend fun reviewerSignIn(code: String): String? {
        val session = (screen as? ScreenState.Pairing)?.session
        val email = tvReviewerEmail
        if (session == null || email == null) return uiString(R.string.reviewer_sign_in_failed)
        return try {
            api.reviewerSignIn(session, email, code)
            null
        } catch (error: CancellationException) {
            throw error
        } catch (error: ApiException) {
            uiString(if (error.error == "invalid_code") R.string.reviewer_sign_in_wrong_code else R.string.reviewer_sign_in_failed)
        } catch (_: Exception) {
            uiString(R.string.reviewer_sign_in_failed)
        }
    }

    private fun uiString(id: Int): String = getApplication<android.app.Application>().resources.getString(id)

    val activeProfileName: String
        get() = when {
            isDemoMode -> uiText(R.string.ui_demo_8a2cc0)
            else -> profiles.firstOrNull { it.id == activeProfileId }?.name ?: "Cablegram"
        }

    val activeProfileAvatarUrl: String?
        get() = profiles.firstOrNull { it.id == activeProfileId }?.resolvedAvatarUrl()

    /** The open profile's subtitle look (#241): changed here, on the phone or on another TV. */
    val subtitleStyle: app.cablegram.player.SubtitleStyle
        get() = app.cablegram.player.SubtitleStyle.from(profiles.firstOrNull { it.id == activeProfileId }?.subtitleStyle)

    private val subtitleStyleStore by lazy { app.cablegram.player.SubtitleStyleStore(getApplication()) }
    private var subtitleStyleEditedAt = 0L
    private var subtitleStyleSave: Job? = null

    /** Shows the new look at once and saves it shortly after the last step, so stepping through values sends one request. */
    fun changeSubtitleStyle(style: app.cablegram.player.SubtitleStyle) {
        val profileId = activeProfileId ?: return
        profiles = profiles.map { if (it.id == profileId) it.copy(subtitleStyle = style.toJson()) else it }
        subtitleStyleEditedAt = android.os.SystemClock.elapsedRealtime()
        rememberEngineSubtitleStyle()
        val currentToken = token ?: return
        if (isDemoMode) return
        subtitleStyleSave?.cancel()
        subtitleStyleSave = viewModelScope.launch {
            delay(700)
            runCatching { api.saveSubtitleStyle(profileId, style, currentToken) }
                .onFailure { if (it is CancellationException) throw it; PairLog.w("Could not save the subtitle style", it) }
        }
    }

    /** LibVLC takes the embedded-subtitle look only when it starts, so the next launch uses the open profile's. */
    private fun rememberEngineSubtitleStyle() {
        val raw = profiles.firstOrNull { it.id == activeProfileId }?.subtitleStyle
        subtitleStyleStore.save(if (raw is kotlinx.serialization.json.JsonObject) app.cablegram.player.SubtitleStyle.from(raw) else null)
    }

    /** A look changed on the phone or another TV; a hint answering this TV's own change of a moment ago is ignored. */
    private suspend fun refreshSubtitleStyles(accountToken: String) {
        if (android.os.SystemClock.elapsedRealtime() - subtitleStyleEditedAt < 4_000) return
        val fresh = runCatching { api.getProfiles(accountToken).profiles }
            .onFailure { if (it is CancellationException) throw it }.getOrNull() ?: return
        val byId = fresh.associateBy { it.id }
        profiles = profiles.map { profile -> byId[profile.id]?.let { profile.copy(subtitleStyle = it.subtitleStyle) } ?: profile }
        rememberEngineSubtitleStyle()
    }

    val uiLanguage: String
        get() {
            val beforeSelection = screen is ScreenState.ProfilePicker || screen is ScreenState.Pairing ||
                screen is ScreenState.Loading || screen is ScreenState.SessionActions
            val selected = if (beforeSelection) null else profiles.firstOrNull { it.id == activeProfileId }
            return app.cablegram.ui.tvUiLanguage(
                profiles.map { it.uiLanguage }, selected?.uiLanguage, supportedLanguages,
            )
        }

    val hasProfiles: Boolean
        get() = profiles.isNotEmpty()

    var screen by mutableStateOf<ScreenState>(ScreenState.Loading)
        private set
    var libraryVideos by mutableStateOf<List<Video>>(emptyList())
        private set
    var isLibraryRefreshing by mutableStateOf(false)
        private set
    var librarySection by mutableStateOf("all")
        private set
    var libraryFocusItemId by mutableStateOf<String?>(null)
        private set
    var libraryShowKey by mutableStateOf<String?>(null)
        private set
    var libraryAds by mutableStateOf<LibraryAds?>(null)
        private set
    var pairingStatus by mutableStateOf<String?>(null)
        private set
    var tvLanIp by mutableStateOf<String?>(null)
        private set
    /** Paired accounts as last read from [authStore]; [lanToken] follows whichever one is active. */
    /**
     * CAB-65/67: more than one account is paired on this TV (a family or a hotel TV). Opening a profile then needs that
     * account's approval, an opened profile closes after the account's idle time, and unpairing removes one account.
     */
    var sharedTv by mutableStateOf(false)
        private set

    @Volatile private var accountCredentials: List<AccountCredential> = emptyList()
        set(value) {
            field = value
            sharedTv = value.size > 1
        }

    /**
     * The LAN credential of the active account. One TV can hold several accounts, and the phone
     * serving a library only accepts the capability minted by that account's pairing, never the PIN.
     */
    private val lanToken: String?
        get() = accountCredentials.firstOrNull { it.sessionId == sessionId }?.lanCapability
    private var phoneJob: Job? = null

    fun selectLibrarySection(section: String) {
        librarySection = section
    }

    fun rememberLibraryExplorer(focusItemId: String?, showKey: String?) {
        libraryFocusItemId = focusItemId
        libraryShowKey = showKey
    }

    fun toggleMyList(videoIds: List<String>, inMyList: Boolean) {
        val ids = videoIds.toSet()
        if (ids.isEmpty()) return
        applyMyListChange(ids, inMyList)
        if (isDemoMode) {
            val saved = savedDemoMyList()
            demoMyListPrefs().edit().putStringSet("ids", if (inMyList) saved + ids else saved - ids).apply()
            return
        }
        val currentToken = token ?: return
        val profileId = activeProfileId ?: return
        viewModelScope.launch {
            runCatching { api.setMyList(profileId, ids.toList(), inMyList, currentToken) }
                .onFailure { applyMyListChange(ids, !inMyList) }
        }
    }

    private fun applyMyListChange(ids: Set<String>, inMyList: Boolean) {
        cachedVideos = cachedVideos.map { video -> if (video.id in ids) video.copy(inMyList = inMyList) else video }
        libraryVideos = cachedVideos
    }

    private fun demoMyListPrefs() =
        getApplication<Application>().getSharedPreferences("cablegram_demo_my_list", Context.MODE_PRIVATE)

    private fun savedDemoMyList(): Set<String> = demoMyListPrefs().getStringSet("ids", emptySet()).orEmpty()

    private fun applyDemoMyList(videos: List<Video>): List<Video> {
        val saved = savedDemoMyList()
        return videos.map { video -> video.copy(inMyList = video.id in saved) }
    }

    /**
     * One-time move of a My List saved on this TV by the previous build into
     * the profile's server-side list, so it appears on every TV.
     */
    private suspend fun migrateLocalMyList(profileId: String, currentToken: String) {
        val prefs = getApplication<Application>().getSharedPreferences("cablegram_my_list", Context.MODE_PRIVATE)
        val key = "profile:$profileId"
        val saved = prefs.getStringSet(key, emptySet()).orEmpty()
        if (saved.isEmpty()) return
        runCatching { api.setMyList(profileId, saved.toList(), true, currentToken) }
            .onSuccess { prefs.edit().remove(key).apply() }
    }

    init {
        refreshLanAddresses()
        PairLog.i("TV start api=${app.cablegram.BuildConfig.API_BASE_URL} emulator=${isEmulatorTv()} tvIp=$tvLanIp")
        viewModelScope.launch {
            while (true) {
                refreshLanAddresses()
                delay(5_000)
            }
        }
        viewModelScope.launch {
            fetchServerCapabilities()
            libraryAds = api.getLibraryAds()
            val accounts = authStore.getAccounts()
            accountCredentials = accounts
            if (accounts.isEmpty()) {
                createPairingSession()
            } else {
                val active = authStore.getActiveAccount() ?: accounts.first()
                token = active.token
                sessionId = active.sessionId
                loadProfiles()
            }
            startProgressFlusher()
        }
    }

    private fun refreshLanAddresses() {
        val scope = viewModelScope
        scope.launch(Dispatchers.IO) {
            val ips = localIpv4Addresses().joinToString("  ·  ").ifBlank { null } ?: localIpv4()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                tvLanIp = ips
            }
        }
    }

    /** T077: pairing completed or library screen re-entered without re-polling. */
    fun continueWithPhoneLibrary() {
        pairingJob?.cancel()
        screen = ScreenState.Library
        startCommandPolling()
        startLibrarySync()
    }

    fun retry() {
        val video = failedPlaybackVideo
        if (video != null) {
            play(video, holdForClip = false)
            return
        }
        viewModelScope.launch {
            val accounts = authStore.getAccounts()
            if (accounts.isEmpty()) createPairingSession() else loadProfiles()
        }
    }

    fun enterDemoMode() {
        pairingJob?.cancel()
        pairingJob = null
        refreshJob?.cancel()
        librarySyncJob?.cancel()
        stopCommandDelivery()
        playbackJob?.cancel()
        isDemoMode = true
        token = null
        sessionId = null
        cachedVideos = applyDemoMyList(demoLibraryVideos())
        libraryVideos = cachedVideos
        screen = ScreenState.Library
    }

    fun refreshLibrary() {
        if (isDemoMode) return
        if (screen !is ScreenState.Library || refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch { loadLibrary(showRefreshIndicator = true) }
    }

    /** Refresh only when the app returns to the foreground; never replace the active library screen. */
    fun refreshLibraryOnResume() {
        refreshLibrary()
        resumePairingPoll()
    }

    /** A pairing code on screen is always being checked; if nothing asks the server about it, start asking again. */
    private fun resumePairingPoll() {
        val session = (screen as? ScreenState.Pairing)?.session ?: return
        if (pairingJob?.isActive == true || isDemoMode) return
        PairLog.w("Pairing code ${PairLog.pinTail(session.pin)} on screen without a check: polling again")
        pairingJob = viewModelScope.launch { pollPairing(session) }
    }

    // ---- Shared TV (CAB-65, CAB-67) ----

    private var lastUserActivityAt = android.os.SystemClock.elapsedRealtime()
    /** The open account's choice (30, 60, 240 or 720 minutes), read when its profile opens. */
    private var sharedTvIdleMinutes = 240

    /** Every remote key press (see MainActivity). */
    fun noteUserActivity() {
        lastUserActivityAt = android.os.SystemClock.elapsedRealtime()
    }

    /** True when an account is open on this TV, so "Remove this account" knows which one. */
    val hasActiveAccount: Boolean get() = accountCredentials.any { it.sessionId == sessionId }

    /**
     * On a shared TV, an opened profile goes back to "Who's watching?" after the account's idle time, and the next
     * profile needs approval again. A video on screen counts as use.
     */
    private fun closeIdleSharedProfile() {
        if (!sharedTv || activeProfileId == null) return
        if (screen is ScreenState.Player || screen is ScreenState.ProfilePicker || screen is ScreenState.Pairing) return
        val idleMs = android.os.SystemClock.elapsedRealtime() - lastUserActivityAt
        if (idleMs < sharedTvIdleMinutes * 60_000L) return
        PairLog.i("Shared TV idle for ${idleMs / 60_000} min: back to Who's watching")
        librarySyncJob?.cancel()
        stopCommandDelivery()
        activeProfileId = null
        cachedVideos = emptyList()
        noteUserActivity()
        if (profiles.isNotEmpty()) {
            screen = ScreenState.ProfilePicker(profiles, message = uiText(R.string.ui_this_tv_wasn_t_used_for_a_while_choose_who_s_watching__9bb395))
        }
        startCommandPolling()
    }

    /** Removes only the open account from this TV; the others and their data stay (CAB-65). */
    fun removeActiveAccount() {
        val account = accountCredentials.firstOrNull { it.sessionId == sessionId } ?: return
        viewModelScope.launch {
            librarySyncJob?.cancel()
            stopCommandDelivery()
            // Revoke it on the server too, so the account's phone stops seeing this TV.
            runCatching { kotlinx.coroutines.withTimeout(5_000) { api.revokeSelf(account.token) } }
            forgetAccount(account)
            PairLog.i("Removed one account from this TV; ${authStore.getAccounts().size} left")
            activeProfileId = null
            token = null
            sessionId = null
            cachedVideos = emptyList()
            loadProfiles()
        }
    }

    /** "Unpair" where the person is: one account on a shared TV, the whole TV otherwise. */
    fun unpairFromHere() {
        if (sharedTv) removeActiveAccount() else signOut()
    }

    fun showProfilePicker() {
        librarySyncJob?.cancel()
        stopCommandDelivery()
        if (profiles.isNotEmpty()) screen = ScreenState.ProfilePicker(profiles)
        startCommandPolling()
    }

    /**
     * Back on "Who's watching?" after switching profile: return to the profile that was playing.
     * False when there is none (app start), so the picker asks before exiting instead.
     */
    fun returnToLibraryFromPicker(): Boolean {
        if (activeProfileId == null || cachedVideos.isEmpty()) return false
        leaveCastPicker()
        pinPrompt = null
        screen = ScreenState.Library
        startLibrarySync()
        startCommandPolling()
        return true
    }

    fun showSessionActions() {
        if (screen is ScreenState.ProfilePicker) leaveCastPicker()
        librarySyncJob?.cancel()
        accountDeletion = null
        if (profiles.isNotEmpty()) screen = ScreenState.SessionActions(profiles)
        // Delete account is offered for an account without an email; others delete on the phone or the web page.
        val currentToken = token ?: return
        telegramOnlyAccount = false
        viewModelScope.launch {
            val me = runCatching { api.meOverview(currentToken) }.getOrNull() ?: return@launch
            if (token == currentToken) telegramOnlyAccount = me.email == null && me.telegramUserId != null
        }
    }

    fun closeSessionActions() {
        cancelAccountDeletion()
        if (cachedVideos.isNotEmpty()) {
            screen = ScreenState.Library
            startLibrarySync()
        }
        else showProfilePicker()
    }

    fun signOutProfile() {
        val currentToken = token
        val profileId = activeProfileId
        val currentSessionId = sessionId
        viewModelScope.launch {
            if (currentToken == null || profileId == null) return@launch
            try {
                runCatching { api.detachProfile(profileId, currentToken) }
                val remainingAccountProfiles = runCatching {
                    api.getProfiles(currentToken).profiles
                }.getOrDefault(emptyList())

                if (remainingAccountProfiles.isEmpty() && currentSessionId != null) {
                    authStore.removeAccount(currentSessionId)
                }
                activeProfileId = null
                cachedVideos = emptyList()
                loadProfiles()
            } catch (error: Exception) {
                screen = ScreenState.SessionActions(profiles, error.userMessage())
            }
        }
    }

    /** The viewer chose to play this Telegram title through the phone instead of signing in to Telegram on this TV. */
    private var phoneRelayChoice: String? = null

    fun playThroughPhone(video: Video, always: Boolean = false) {
        phoneRelayChoice = video.id
        if (always) telegram.setViaPhone(true)
        play(video)
    }

    /** [holdForClip] is false for casts, remote commands and retries: those start the moment the title is ready. */
    fun play(video: Video, holdForClip: Boolean = true) {
        // Diagnostics redact the playing title wherever an error message repeats it.
        SentryScrubber.rememberName(video.title)
        // The same title continuing (after the Telegram password prompt, say) keeps the phone's command open.
        if (remoteTitleCommand?.second != video.id) finishRemoteTitle("superseded")
        castApp?.mediaSession?.begin(video.id, video.title ?: "Cablegram", video.posterUrl, video.durationSeconds?.times(1000L))
        // T077 / R-7: the server catalog is the single source of truth.
        // Playback resolution always goes through the control plane (`getPlayback`),
        // which resolves the serving phone from registered device LAN hints.
        // Legacy direct-to-phone lookup (`phone:` ids, NSD, relay) is retired.
        if (isDemoMode || isDemoVideoId(video.id)) {
            val url = demoPlaybackUrl(video.id) ?: return
            librarySyncJob?.cancel()
            failedPlaybackVideo = null
            playbackJob?.cancel()
            val id = beginSignature(video, signatureUrl(), holdForClip = holdForClip)
            presentReadyPlayback(ScreenState.Player(video, PlaybackResponse(status = "ready", url = url)), id)
            return
        }
        val currentToken = token ?: return
        // A Telegram title while this TV is still signing in to Telegram (starting, waiting for the phone's approval, or for
        // the password): say that signing in here saves the phone's battery and data, and play once it is done, instead of
        // quietly streaming through the phone. The viewer can still choose the phone, once or always.
        if (video.source == "telegram" && telegram.status.value.isSigningIn() && phoneRelayChoice != video.id && !telegram.viaPhone.value) {
            screen = ScreenState.TelegramPassword(video)
            return
        }
        librarySyncJob?.cancel()
        failedPlaybackVideo = null
        val loadingUrl = signatureUrl()
        playbackJob?.cancel()
        val id = beginSignature(video, loadingUrl, holdForClip = holdForClip)
        playbackJob = viewModelScope.launch { awaitPlayback(video, currentToken, loadingUrl, id) }
    }

    fun requestTranscode(video: Video) {
        val currentToken = token ?: return
        val loadingUrl = signatureUrl()
        val id = beginSignature(video, loadingUrl, converting = true)
        playbackJob?.cancel(); playbackJob = viewModelScope.launch {
            try {
                api.requestTranscode(video.id, "manual_client_fallback", currentToken)
                awaitPlayback(video, currentToken, loadingUrl, id)
            }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                castApp?.mediaSession?.stop(com.google.android.gms.cast.MediaStatus.IDLE_REASON_ERROR)
                screen = ScreenState.Error(uiText(R.string.ui_can_t_convert_this_video_260740), error.userMessage(), convertibleVideo = video, canGoBack = true)
            }
        }
    }

    /** Leaving the wait screen only stops polling; the server keeps converting in the background. */
    fun cancelResolving() {
        finishRemoteTitle("cancelled")
        playbackJob?.cancel()
        playbackJob = null
        failedPlaybackVideo = null
        closePlayer()
    }

    private suspend fun awaitPlayback(video: Video, currentToken: String, initialLoadingUrl: String, attemptId: String) {
        var currentLoadingUrl = initialLoadingUrl
        var currentVideo = video
        try {
            while (true) {
                var awaitingApproval = false
                val playback = api.getPlayback(
                    currentVideo.id, currentToken, lanToken,
                    telegramUrl = telegram::streamUrl,
                    telegramPhoneId = telegram::phoneDeviceId,
                    cloudStream = ::cloudStreamUrl,
                    onStatus = { label ->
                        // Live status from the API while it works (e.g. approval wait).
                        screen = ScreenState.Resolving(
                            video = currentVideo,
                            loadingVideoUrl = currentLoadingUrl,
                            signatureAttemptId = attemptId,
                            prepareLabel = label,
                        )
                    },
                    onAwaitingApproval = {
                        // Show the permit panel the moment the grant is raised.
                        awaitingApproval = true
                        screen = ScreenState.Resolving(
                            video = currentVideo,
                            loadingVideoUrl = currentLoadingUrl,
                            signatureAttemptId = attemptId,
                            prepareLabel = uiText(R.string.ui_waiting_for_your_phone_to_approve_ec56d7),
                            awaitingApproval = true,
                        )
                    },
                )
                awaitingApproval = playback.status == "preparing" && awaitingApproval
                currentVideo = currentVideo.copy(
                    title = playback.title?.takeIf { it.isNotBlank() } ?: currentVideo.title,
                    posterUrl = playback.posterUrl ?: currentVideo.posterUrl,
                )
                if (playback.status == "ready" && playback.url != null) {
                    currentVideo = currentVideo.copy(
                        ingestProgress = 100,
                        ingestStage = "ready",
                        ingestLabel = uiText(R.string.ui_ready_5fa7aa),
                        tier = if (currentVideo.tier == "ingesting" || currentVideo.tier == "evicted") "hot+r2" else currentVideo.tier,
                    )
                    cachedVideos = cachedVideos.map { if (it.id == currentVideo.id) currentVideo else it }
                    libraryVideos = cachedVideos
                    // Playback responses carry no progress; resume from the
                    // profile's catalog position so Resume / Start over appears.
                    presentReadyPlayback(ScreenState.Player(
                        currentVideo,
                        playback.copy(resumePositionSeconds = playback.resumePositionSeconds ?: video.resumePositionSeconds),
                    ), attemptId)
                    break
                }
                if (playback.status == "denied") {
                    castApp?.mediaSession?.stop(com.google.android.gms.cast.MediaStatus.IDLE_REASON_ERROR)
                    playbackJob?.cancel()
                    failedPlaybackVideo = currentVideo
                    val reason = playback.failureReason
                    if (reason != null) {
                        data class FailureAction(val titleRes: Int, val messageRes: Int, val buttonRes: Int, val action: () -> Unit)
                        val config = when (reason) {
                            "telegram_not_connected" -> FailureAction(
                                R.string.ui_connect_telegram_title,
                                R.string.ui_telegram_not_connected_message,
                                R.string.ui_connect_telegram_button,
                                ::openTelegramSettings,
                            )
                            "phone_lost_file" -> FailureAction(
                                R.string.ui_video_unavailable_title,
                                R.string.ui_phone_lost_file_message,
                                R.string.ui_back_to_library_008e42,
                                ::closePlayer,
                            )
                            "phone_replaced" -> FailureAction(
                                R.string.ui_video_unavailable_title,
                                R.string.ui_phone_replaced_message,
                                R.string.ui_back_to_library_008e42,
                                ::closePlayer,
                            )
                            "phone_offline" -> FailureAction(
                                R.string.ui_phone_offline_title,
                                R.string.ui_phone_offline_message,
                                R.string.ui_back_to_library_008e42,
                                ::closePlayer,
                            )
                            "cloud_disconnected" -> FailureAction(
                                R.string.ui_storage_disconnected_title,
                                R.string.ui_cloud_disconnected_message,
                                R.string.ui_back_to_library_008e42,
                                ::closePlayer,
                            )
                            "cloud_credentials_rejected" -> FailureAction(
                                R.string.ui_storage_credentials_rejected_title,
                                R.string.ui_cloud_credentials_rejected_message,
                                R.string.ui_back_to_library_008e42,
                                ::closePlayer,
                            )
                            "cloud_limited" -> FailureAction(
                                R.string.ui_storage_limited_title,
                                R.string.ui_cloud_limited_message,
                                R.string.ui_back_to_library_008e42,
                                ::closePlayer,
                            )
                            else -> FailureAction(
                                R.string.ui_can_t_play_this_video_7cfde0,
                                R.string.ui_unknown_playback_failure_message,
                                R.string.ui_back_to_library_008e42,
                                ::closePlayer,
                            )
                        }
                        val withRetry = reason == "cloud_limited" || reason == "phone_offline" || reason == "unknown" ||
                            (reason !in setOf("telegram_not_connected", "phone_lost_file", "phone_replaced", "cloud_disconnected", "cloud_credentials_rejected"))
                        screen = ScreenState.Error(
                            title = uiText(config.titleRes),
                            message = playback.prepareLabel?.takeIf { it.isNotBlank() } ?: uiText(config.messageRes),
                            canGoBack = true,
                            primaryActionLabel = uiText(config.buttonRes),
                            onPrimaryAction = config.action,
                            secondaryActionLabel = if (withRetry) uiText(R.string.ui_try_again_d8b839) else null,
                            onSecondaryAction = if (withRetry) ::retry else null,
                        )
                    } else {
                        // T075 / R-5: private playback was not approved — show why and stop.
                        screen = ScreenState.Error(
                            uiText(R.string.ui_playback_wasn_t_approved_5cb346),
                            playback.prepareLabel ?: uiText(R.string.ui_your_phone_didn_t_approve_this_title_press_try_again_t_6fe116),
                            canSignOut = false,
                            removableVideo = null,
                            canGoBack = true,
                        )
                    }
                    break
                }
                if (playback.status != "preparing" && playback.status != "transcoding") {
                    throw IllegalStateException("Video is not available")
                }
                if (playback.loadingVideoUrl != null && currentLoadingUrl.isEmpty()) {
                    currentLoadingUrl = playback.loadingVideoUrl
                }
                cachedVideos = cachedVideos.map { if (it.id == currentVideo.id) currentVideo else it }
                libraryVideos = cachedVideos
                screen = ScreenState.Resolving(
                    video = currentVideo,
                    converting = playback.status == "transcoding",
                    loadingVideoUrl = currentLoadingUrl.ifEmpty { playback.loadingVideoUrl },
                    prepareProgress = playback.prepareProgress,
                    prepareStage = playback.prepareStage,
                    prepareLabel = playback.prepareLabel,
                    awaitingApproval = awaitingApproval,
                    signatureAttemptId = attemptId,
                )
                delay((playback.pollAfterSeconds ?: 2) * 1_000L)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            castApp?.mediaSession?.stop(com.google.android.gms.cast.MediaStatus.IDLE_REASON_ERROR)
            failedPlaybackVideo = currentVideo
            val removableVideo = if ((error as? ApiException)?.statusCode == 409) video else null
            screen = ScreenState.Error(
                title = uiText(R.string.ui_can_t_play_this_video_7cfde0),
                message = playbackError(error),
                removableVideo = removableVideo,
                canGoBack = true,
            )
        }
    }

    fun removeUnavailableVideo(video: Video) {
        val currentToken = token ?: return
        viewModelScope.launch {
            try {
                api.deleteFailedVideo(video.id, currentToken)
                failedPlaybackVideo = null
                cachedVideos = cachedVideos.filterNot { it.id == video.id }
                libraryVideos = cachedVideos
                screen = ScreenState.Library
                startLibrarySync()
            } catch (error: Exception) {
                screen = ScreenState.Error(uiText(R.string.ui_can_t_remove_this_video_51b490), error.userMessage(), canGoBack = true)
            }
        }
    }

    fun closePlayer() {
        signatureGate.cancel()
        releaseJob?.cancel(); readyPlayer = null
        signatureAttemptId = null
        castApp?.mediaSession?.stop()
        playbackReporter.stopped()
        phoneRelayChoice = null
        telegram.releasePlayback()
        finishRemoteTitle("cancelled")
        // Do not leave player actions queued for the next title.
        val stoppingId = playerCommands.first?.takeIf { it.command == "stop" }?.id
        playerCommands.snapshot().filter { it.id != stoppingId }
            .forEach { finishCommand(it.id, "player_closed") }
        playerCommands.clear()
        val closing = (screen as? ScreenState.Player)?.video?.id
        lastPlayerReport?.takeIf { it.first == closing }?.let { (videoId, position, duration) ->
            cachedVideos = cachedVideos.withStoppedAt(videoId, position, duration, ServerClock.shared.now())
        }
        lastPlayerReport = null
        libraryVideos = cachedVideos
        screen = ScreenState.Library
        if (!isDemoMode) startLibrarySync()
    }

    fun openTelegramSettings() {
        closePlayer()
        selectLibrarySection("settings")
        telegram.connectStandalone()
    }

    fun reportPlaybackState(videoId: String, positionSeconds: Int, durationSeconds: Int?, isPlaying: Boolean, volume: Int, muted: Boolean, engine: String? = null) {
        lastPlayerPosition = videoId to positionSeconds
        lastPlayerReport = Triple(videoId, positionSeconds, durationSeconds)
        castApp?.mediaSession?.progress(positionSeconds * 1000L, isPlaying)
        playingVideo(videoId)?.let { video ->
            if (isPlaying) playbackReporter.playing(video.id, video.originIdentity, positionSeconds * 1000L, volume.takeIf { !muted })
            else playbackReporter.paused(video.id, video.originIdentity, positionSeconds * 1000L, volume.takeIf { !muted })
        }
        if (isPlaying) remotePlaybackResult(videoId, null)
        if (isDemoMode || isDemoVideoId(videoId)) return
        val currentToken = token ?: return
        val state = when {
            isPlaying -> "playing"
            durationSeconds != null && durationSeconds > 0 &&
                positionSeconds >= durationSeconds * 95 / 100 -> "completed"
            else -> "paused"
        }
        // The time playback changed, taken before the upload: an upload that fails after a timeout must not date the
        // update later than a newer one (ProgressQueue orders by this time).
        val observedAt = ServerClock.shared.now()
        val clockKnown = ServerClock.shared.learnedThisBoot
        val account = sessionId
        viewModelScope.launch {
            runCatching {
                api.updateProgress(
                    videoId, positionSeconds, currentToken, activeProfileId,
                    state = state, durationSeconds = durationSeconds,
                    // Updates go out in parallel and can arrive out of order; with the time they were made the server
                    // keeps the newest (CAB-23). Until this boot has seen the server's clock, the server's arrival
                    // time is safer than a guess that could be minutes ahead and block later updates.
                    clientUpdatedAt = observedAt.takeIf { clockKnown },
                )
            }.onFailure { error ->
                when {
                    error.isUnauthorized() -> onSessionUnauthorized(currentToken)
                    // The profile was deleted (from the phone): leave it instead of queueing
                    // progress that can never be accepted.
                    (error as? ApiException)?.statusCode == 403 -> onProfileGone()
                    (error as? ApiException)?.statusCode == 410 -> onMediaDeleted(videoId)
                    error.isPermanentRejection() -> Unit
                    else -> progressQueue.enqueue(videoId, activeProfileId, positionSeconds, state, durationSeconds, observedAt, account)
                }
            }
        }
    }

    /**
     * R-3: drain the durable progress queue oldest-first. Runs on startup and
     * then retries on a rhythm while the app is alive; each success removes
     * its entry, each failure leaves the queue untouched for the next round.
     */
    private fun startProgressFlusher() {
        flushJob?.cancel()
        flushJob = viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(30_000)
                flushProgressQueue()
            }
        }
    }

    suspend fun flushProgressQueue() {
        val currentToken = token ?: return
        flushProgress(
            progressQueue,
            upload = { entry ->
                api.updateProgress(
                    entry.videoId,
                    entry.positionSeconds,
                    currentToken,
                    entry.profileId,
                    state = entry.state,
                    durationSeconds = entry.durationSeconds,
                    clientUpdatedAt = entry.clientUpdatedAt,
                )
            },
            isPermanentRejection = { it.isPermanentRejection() },
            include = { it.accountId == null || it.accountId == sessionId },
        )
    }

    suspend fun renewPlayback(videoId: String): PlaybackResponse? {
        if (isDemoMode) return null
        val currentToken = token ?: return null
        return runCatching { api.getPlayback(videoId, currentToken, lanToken, telegramUrl = telegram::streamUrl, telegramPhoneId = telegram::phoneDeviceId, cloudStream = ::cloudStreamUrl) }.getOrNull()
    }

    fun signOut() {
        pairingJob?.cancel()
        refreshJob?.cancel()
        librarySyncJob?.cancel()
        stopCommandDelivery()
        viewModelScope.launch {
            isDemoMode = false
            // Revoke server-side too; clearing only local tokens left the device active.
            authStore.getAccounts().forEach { account ->
                runCatching { kotlinx.coroutines.withTimeout(5_000) { api.revokeSelf(account.token) } }
            }
            authStore.clear()
            app.cablegram.data.LanPosterAuth.clear()
            app.cablegram.data.LanTls.clear()
            telegram.signOutAndWipe()
            forgetAllAccountData()
            token = null
            sessionId = null
            activeProfileId = null
            profileAccounts.clear()
            profiles = emptyList()
            cachedVideos = emptyList()
            createPairingSession()
        }
    }

    fun chooseProfile(profile: Profile) {
        // R-4 / FR-008: profiles with a PIN must be unlocked on the TV first.
        if (profile.pinSet && unlockedProfileIds[profile.id] != true) {
            pinPrompt = profile.id
            screen = ScreenState.ProfilePicker(profiles, pinPromptFor = profile)
            return
        }
        proceedWithProfile(profile)
    }

    /** R-4: PIN keypad callback — verifies against the control plane. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun submitProfilePin(pin: String) {
        val profile = profiles.firstOrNull { it.id == pinPrompt } ?: return
        if (profile.pinSet && unlockedProfileIds[profile.id] != true) {
            screen = ScreenState.ProfilePicker(profiles, pending = true, pinPromptFor = profile, pinDigits = pin.length)
            viewModelScope.launch {
                val code = runCatching {
                    api.unlockProfile(profile.id, pin, profileAccounts[profile.id]?.token ?: token ?: return@launch)
                }.getOrNull()
                if (code != null && code in 200..299) {
                    unlockedProfileIds[profile.id] = true
                    pinPrompt = null
                    proceedWithProfile(profile)
                } else {
                    // A lockout or network failure used to read "Wrong PIN", so people kept retrying
                    // the right PIN.
                    val message = when (code) {
                        403 -> uiText(R.string.ui_wrong_pin_try_again_c5ce26)
                        429 -> uiText(R.string.ui_too_many_tries_this_profile_is_locked_for_15_minutes_21bd30)
                        else -> uiText(R.string.ui_couldn_t_check_the_pin_check_the_connection_and_try_ag_ce4d77)
                    }
                    screen = ScreenState.ProfilePicker(profiles, pinPromptFor = profile, pinError = message)
                }
            }
        } else {
            proceedWithProfile(profile)
        }
    }

    fun cancelProfilePin() {
        pinPrompt = null
        screen = ScreenState.ProfilePicker(profiles)
    }

    /** R-4: emits keypad digit presses so the UI can show the masked length. */
    fun onPinDigit() {
        val profile = profiles.firstOrNull { it.id == pinPrompt } ?: return
        val current = screen as? ScreenState.ProfilePicker ?: return
        screen = current.copy(pinDigits = (current.pinDigits + 1).coerceAtMost(8))
    }

    private fun proceedWithProfile(profile: Profile) {
        val account = profileAccounts[profile.id]
        val currentToken = account?.token ?: token ?: return
        val currentSessionId = account?.sessionId ?: sessionId
        val previousToken = token
        val previousSessionId = sessionId
        token = currentToken
        sessionId = currentSessionId
        withdrawProfileSwitch()
        screen = ScreenState.ProfilePicker(profiles, pending = true, message = uiText(R.string.ui_opening_profile_08573a))
        profileSwitchJob = viewModelScope.launch {
            suspend fun open() {
                waitingSwitch = null
                activeProfileId = profile.id
                rememberEngineSubtitleStyle()
                if (currentSessionId != null) authStore.setActiveSessionId(currentSessionId)
                api.attachProfile(profile.id, currentToken)
                noteUserActivity()
                // CAB-67: how long this account's profile may stay open without use on a shared TV.
                sharedTvIdleMinutes = runCatching { api.sharedTvIdleMinutes(currentToken) }.getOrNull() ?: 240
                loadLibrary()
            }
            // Not opened: the TV stays with the account it was showing.
            fun refuse(message: String) {
                waitingSwitch = null
                token = previousToken ?: currentToken
                sessionId = previousSessionId ?: currentSessionId
                screen = ScreenState.ProfilePicker(profiles, message = message)
            }
            try {
                val request = api.requestProfileSwitch(profile.id, deviceName(), currentToken)
                if (request.status == "approved") return@launch open()
                // Profile lock: Telegram bot (or phone when linked) has to allow it.
                val me = runCatching { api.meOverview(currentToken) }.getOrNull()
                awaitingBotBlocked = request.botBlocked || (me?.telegramBotBlocked == true)
                awaitingTelegramOnly = me?.email == null
                awaitingBotLinked = me?.telegramBotLinked == true
                waitingSwitch = request.requestId to currentToken
                screen = ScreenState.ProfilePicker(profiles, awaitingPhoneFor = profile)
                while (true) {
                    // The server pushes the answer; the timeout is the fallback for a missed push.
                    withTimeoutOrNull(SWITCH_POLL_MS) { switchWake.receive() }
                    // A missed poll (Wi-Fi blip) keeps waiting; the server expires the request.
                    val status = try {
                        api.getProfileSwitchRequest(request.requestId, currentToken).status
                    } catch (_: java.io.IOException) {
                        null
                    }
                    when (status) {
                        "approved" -> return@launch open()
                        "denied" -> return@launch refuse(uiText(R.string.ui_your_phone_didn_t_allow_3272a3, profile.name))
                        "expired" -> return@launch refuse(uiText(R.string.ui_nobody_allowed_on_a_phone_in_time_try_again_39ef3f, profile.name))
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                refuse(error.userMessage())
            }
        }
    }

    /** Back or Cancel while the TV waits for a phone: stop waiting and withdraw the request. */
    fun cancelProfileApproval() {
        withdrawProfileSwitch()
        screen = ScreenState.ProfilePicker(profiles)
    }

    private fun withdrawProfileSwitch() {
        profileSwitchJob?.cancel()
        profileSwitchJob = null
        val (requestId, requestToken) = waitingSwitch ?: return
        waitingSwitch = null
        viewModelScope.launch { runCatching { api.cancelProfileSwitch(requestId, requestToken) } }
    }

    fun addProfile(name: String) {
        val currentToken = token ?: return
        viewModelScope.launch {
            try { api.createProfile(name, currentToken); loadProfiles() }
            catch (error: Exception) { screen = ScreenState.ProfilePicker(profiles, message = error.userMessage()) }
        }
    }

    /**
     * "New PIN" on the pairing screen. Not [retry]: with profiles on this TV, retry reloads them and so
     * left the pairing screen for the profile picker instead of showing a new code.
     */
    fun newPin() {
        viewModelScope.launch { createPairingSession() }
    }

    fun startProfilePairing() {
        librarySyncJob?.cancel()
        stopCommandDelivery()
        viewModelScope.launch { createPairingSession() }
    }

    fun cancelProfilePairing() {
        // Nothing to go back to: keep the code on screen, and keep asking the server whether a phone claimed it.
        if (profiles.isEmpty()) return
        pairingJob?.cancel()
        pairingJob = null
        screen = ScreenState.ProfilePicker(profiles)
        startCommandPolling()
    }

    private suspend fun createPairingSession() {
        val currentJob = currentCoroutineContext()[Job]
        if (pairingJob !== currentJob) pairingJob?.cancel()
        // "New PIN" keeps the pairing screen (and its focused button) mounted;
        // only the code changes.
        if (screen !is ScreenState.Pairing) screen = ScreenState.Loading
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        try {
            // ANDROID_ID, hashed by the server: keeps the free relay allowance per physical TV.
            val hardwareId = runCatching {
                android.provider.Settings.Secure.getString(getApplication<android.app.Application>().contentResolver, android.provider.Settings.Secure.ANDROID_ID)
            }.getOrNull()
            val session = api.createDeviceSession(deviceName, hardwareId, ownServer = !authStore.usesDefaultServer)
            // A New PIN press can still be in flight when demo mode opens (instrumented tests);
            // a late session must not replace it.
            if (isDemoMode) return
            PairLog.i("TV session ok ${PairLog.pinTail(session.pin)} session=${session.sessionId} tvIp=$tvLanIp")
            screen = ScreenState.Pairing(session)
            viewModelScope.launch {
                tvReviewerEmail = if (authStore.usesDefaultServer) api.tvReviewerEmail() else null
                telegramBotUsername = if (authStore.usesDefaultServer) api.telegramBotMethod() else null
            }
            // Another call may have started a poll while this one waited for the server: only one PIN is polled.
            pairingJob?.takeIf { it !== currentJob }?.cancel()
            pairingJob = viewModelScope.launch { pollPairing(session) }
        } catch (_: CancellationException) {
            throw CancellationException()
        } catch (error: Exception) {
            if (isDemoMode) return
            val pin = (0..999_999).random().toString().padStart(6, '0')
            val qr = app.cablegram.data.pairLink(app.cablegram.BuildConfig.WEB_APP_BASE, pin, deviceName, ownServer = !authStore.usesDefaultServer)
            screen = ScreenState.Pairing(
                DeviceSession(
                    sessionId = java.util.UUID.randomUUID().toString(),
                    pairingToken = pin,
                    pin = pin,
                    qrUrl = qr,
                    phoneQrUrl = qr,
                    expiresAt = "",
                ),
            )
            PairLog.e("TV createDeviceSession failed, offline PIN ${PairLog.pinTail(pin)}", error)
            pairingStatus = uiText(R.string.ui_api_unreachable_phone_qr_still_works_on_this_wi_fi_cfb036)
        }
    }

    private suspend fun pollPairing(session: DeviceSession) {
        while (true) {
            delay(2_000)
            // The PIN is no longer on screen (paired, cancelled, another screen): nothing waits for it.
            if ((screen as? ScreenState.Pairing)?.session?.sessionId != session.sessionId) return
            try {
                val result = api.getPairingStatus(session.sessionId, session.pairingToken)
                PairLog.i(
                    "TV poll status=${result.status} host=${result.phoneHost} port=${result.phonePort} " +
                        "public=${result.phonePublicBaseUrl} ${PairLog.pinTail(session.pin)}",
                )
                if (result.status == "paired" && result.token != null) {
                    val pairedSessionId = result.sessionId ?: session.sessionId
                    val pairedToken = result.token
                    // The device capability authenticates LAN media (FR-016 / R-1). It is kept with
                    // this account: pairing another account on the same TV must not replace it.
                    val lanCapability = result.lanCapability?.takeIf { it.isNotBlank() }
                    val account = AccountCredential(
                        sessionId = pairedSessionId,
                        token = pairedToken,
                        userId = extractUserIdFromToken(pairedToken),
                        lanCapability = lanCapability,
                    )
                    replaceSameHousehold(account)
                    authStore.saveAccount(account)
                    accountCredentials = authStore.getAccounts()
                    connectedWelcome = true
                    token = pairedToken
                    sessionId = pairedSessionId
                    PairLog.i("LAN capability stored ${PairLog.pinTail(lanCapability)}")
                    // A fresh pairing always goes through "Who's watching?": opening
                    // the library here skipped profile selection (no progress, no
                    // resume) and bypassed profile PINs.
                    pairingStatus = uiText(R.string.ui_phone_paired_choose_who_s_watching_9e5cf5)
                    loadProfiles()
                    return
                }
                if (result.status == "paired") {
                    pairingStatus = uiText(R.string.ui_phone_paired_opening_the_library_3954f7)
                    connectedWelcome = true
                    continueWithPhoneLibrary()
                    return
                }
                // The server answers an expired PIN with 200 {"status":"expired"}, not 410: show a new one instead of
                // polling the dead PIN every 2 s for as long as the app runs.
                if (result.status == "expired") {
                    PairLog.w("TV pairing expired, new PIN")
                    createPairingSession()
                    return
                }
                if (result.status == "name_required") {
                    screen = ScreenState.Pairing(session, nameRequired = true)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: ApiException) {
                if (error.statusCode == 410) {
                    PairLog.w("TV pairing expired (410), new PIN")
                    createPairingSession()
                    return
                }
                PairLog.w("TV poll ApiException ${error.statusCode} ${error.userMessage()}", error)
                pairingStatus = error.userMessage()
            } catch (error: Exception) {
                PairLog.w("TV poll failed ${error.message}", error)
                pairingStatus = error.userMessage()
            }
        }
    }

    private suspend fun loadProfiles() {
        accountWasDeleted = false
        val accounts = authStore.getAccounts()
        accountCredentials = accounts
        if (accounts.isEmpty()) {
            token = null
            sessionId = null
            activeProfileId = null
            createPairingSession()
            return
        }

        val allProfiles = mutableListOf<Profile>()
        val newProfileAccounts = mutableMapOf<String, AccountCredential>()
        var hasAuthError = false
        var lastErrorMessage: String? = null

        for (account in accounts) {
            try {
                var result = api.getProfiles(account.token).profiles
                var attempt = 0
                while (result.isEmpty() && attempt < 5) {
                    delay(400)
                    result = api.getProfiles(account.token).profiles
                    attempt++
                }
                if (result.isEmpty()) {
                    authStore.removeAccount(account.sessionId)
                } else {
                    for (p in result) {
                        allProfiles.add(p)
                        newProfileAccounts[p.id] = account
                    }
                }
            } catch (error: ApiException) {
                if (error.statusCode == 401) {
                    hasAuthError = true
                    forgetAccount(account)
                } else {
                    lastErrorMessage = error.userMessage()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                lastErrorMessage = error.userMessage()
            }
        }

        if (allProfiles.isEmpty()) {
            val remainingAccounts = authStore.getAccounts()
            if (remainingAccounts.isEmpty() || hasAuthError) {
                authStore.clear()
                // Revoked or unpaired: nothing of the household's Telegram may stay on this TV.
                telegram.signOutAndWipe()
                forgetAllAccountData()
                token = null
                sessionId = null
                activeProfileId = null
                createPairingSession()
            } else {
                screen = ScreenState.Error(uiText(R.string.ui_profiles_unavailable_ea6ad2), lastErrorMessage ?: uiText(R.string.ui_could_not_load_profiles_a6c9d7), canSignOut = true)
            }
            return
        }

        profiles = allProfiles
        profileAccounts.clear()
        profileAccounts.putAll(newProfileAccounts)

        val activeAccount = activeProfileId?.let { profileAccounts[it] }
            ?: authStore.getActiveAccount()
            ?: accounts.first()
        token = activeAccount.token
        sessionId = activeAccount.sessionId
        castApp?.mediaSession?.identify(deviceIdOf(activeAccount.token))

        screen = ScreenState.ProfilePicker(profiles)
        startCommandPolling()
    }

    private fun deviceName() = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private suspend fun loadLibrary(showRefreshIndicator: Boolean = false) {
        val currentToken = token ?: return
        if (cachedVideos.isEmpty()) screen = ScreenState.Loading
        else if (showRefreshIndicator) isLibraryRefreshing = true
        try {
            activeProfileId?.let { migrateLocalMyList(it, currentToken) }
            cachedVideos = api.getVideos(currentToken, lanToken, activeProfileId).videos
            libraryVideos = cachedVideos
            screen = ScreenState.Library
            castApp?.mediaSession?.identify(deviceIdOf(currentToken))
            startLibrarySync()
            startCommandPolling()
            resumeCastTitle()
            telegram.sync(currentToken, sessionId)
        } catch (error: ApiException) {
            if (error.statusCode == 401) {
                val currentSessionId = sessionId
                if (currentSessionId != null) {
                    forgetAccount(accountCredentials.firstOrNull { it.sessionId == currentSessionId }
                        ?: AccountCredential(currentSessionId, currentToken))
                }
                activeProfileId = null
                loadProfiles()
            } else {
                screen = ScreenState.Error(uiText(R.string.ui_library_unavailable_357219), error.userMessage(), canSignOut = true)
            }
        } catch (_: CancellationException) {
            throw CancellationException()
        } catch (error: Exception) {
            screen = ScreenState.Error(uiText(R.string.ui_library_unavailable_357219), error.userMessage(), canSignOut = true)
        } finally {
            isLibraryRefreshing = false
        }
    }

    private fun isEmulatorTv(): Boolean {
        val hardware = Build.HARDWARE.lowercase()
        return hardware.contains("goldfish") || hardware.contains("ranchu")
            || Build.FINGERPRINT.contains("generic")
            || tvLanIp?.startsWith("10.0.2.") == true
    }

    /**
     * A "something changed" hint from the server. It carries no data: the library sync loop refetches (a 304 when
     * nothing differs) and keeps the grid's focus and scroll. Playback is never touched: that loop only runs on the
     * library screen. Unknown scopes are ignored. A catalog hint also comes when a subtitle is saved, synced or
     * removed on the phone, so a playing title rechecks its subtitles (unchanged ones are left alone).
     */
    private fun handleServerChange(scope: String, profileId: String?, account: AccountCredential) {
        when (scope) {
            "catalog" -> if (account.token == token) {
                if (screen is ScreenState.Player) subtitleRefreshVersion++
                if (profileId == null || profileId == activeProfileId) libraryWake.trySend(Unit)
            }
            "profileSwitch" -> switchWake.trySend(Unit)
            "profiles" -> {
                // With a profile open, only its subtitle look matters here (the picker reloads the list when it shows).
                if (screen !is ScreenState.ProfilePicker) {
                    if (account.token == token && activeProfileId != null && !isDemoMode) viewModelScope.launch { refreshSubtitleStyles(account.token) }
                    return
                }
                // Only the idle picker shows the profile list; refreshing it must not disturb a PIN or an approval in progress.
                val picker = screen as? ScreenState.ProfilePicker ?: return
                if (picker.pending || picker.pinPromptFor != null || picker.awaitingPhoneFor != null || isDemoMode) return
                viewModelScope.launch { loadProfiles() }
            }
        }
    }

    /** The playing title's Cablegram subtitles, fetched again after a hint or a reload_subtitles command. */
    suspend fun fetchPlayingSubtitles(videoId: String): app.cablegram.data.SubtitlePlaybackResponse? {
        val currentToken = token ?: return null
        if (isDemoMode || isDemoVideoId(videoId)) return null
        return runCatching { api.fetchSubtitlePlayback(videoId, currentToken) }.getOrNull()
    }

    /** What the player shows, for the phone's Subtitles screen (sent with the playback report). */
    fun reportSubtitles(current: app.cablegram.data.ReportedSubtitle?, tracks: List<app.cablegram.data.ReportedSubtitle>?) {
        (screen as? ScreenState.Player)?.video?.let { playingVideo(it.id) } ?: return
        playbackReporter.subtitles(current, tracks)
    }

    /** Re-sends the player's last report while a title is open, so the server's copy stays fresh (#249). */
    fun refreshPlaybackReport() {
        if (screen is ScreenState.Player) playbackReporter.refresh()
    }

    private fun startCommandPolling() {
        if (isDemoMode || commandJob?.isActive == true) return
        // Nothing plays when the TV starts taking commands: replace whatever "paused" the server kept from before (a
        // restart, a player left with Home). Sent once; the reporter skips a repeated "stopped".
        if (screen !is ScreenState.Player) playbackReporter.stopped()
        commandJob = viewModelScope.launch {
            while (true) {
                val storedAccounts = authStore.getAccounts()
                val accounts = if (screen is ScreenState.ProfilePicker) storedAccounts else storedAccounts.filter {
                    it.token == token || commandJournal.pending(it.sessionId).isNotEmpty() ||
                        castHold.command != null && deviceIdOf(it.token) == castHold.launch?.targetDeviceId
                }
                commandDelivery.setAccounts(accounts)
                commandJournal.executing().forEach { record ->
                    val id = record.command.id
                    if (record.command.expiresAtMs == null || record.command.expiresAtMs <= System.currentTimeMillis()) {
                        finishCommand(id, "expired")
                        if (castHold.command?.id == id) {
                            castHold.clear(); pendingCastLaunch = null; castPickerBanner = null
                        }
                        if (remoteTitleCommand?.first == id) {
                            remoteTitleCommand = null
                            cancelResolving()
                        }
                    } else if (screen is ScreenState.Loading && castHold.command?.id == id) {
                        // Profile selection may need a slow library fetch; the original TTL still applies.
                    } else if (screen is ScreenState.Error || !screen.acceptsCommandPolling()) {
                        finishCommand(id, "screen_unavailable")
                    }
                }
                commandJournal.prune()
                delay(1_000)
            }
        }
    }

    private fun stopCommandDelivery() {
        leaveCastPicker()
        commandJob?.cancel()
        commandJob = null
        commandJournal.executing().forEach { finishCommand(it.command.id, "session_closed") }
        remoteTitleCommand = null
        commandDelivery.stop()
        playerCommands.clear()
        navCommands.clear()
    }

    private var cloudStreamServer: CloudStreamServer? = null
    private var lanStreamServer: CloudStreamServer? = null

    /**
     * CAB-48: a local URL for the phone's HTTPS LAN stream. LibVLC cannot pin the phone's certificate; this proxy's client
     * does, and it fetches only addresses with a pin.
     */
    private fun lanStreamUrl(url: String): String? {
        val server = synchronized(this) {
            lanStreamServer ?: CloudStreamServer(
                http = app.cablegram.data.LanTls.pinned(
                    app.cablegram.data.cablegramHttpClient()
                        .followRedirects(false)
                        .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                        .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
                        .build(),
                ),
                allowed = { it.isHttps && app.cablegram.data.LanTls.isPinned(it.host, it.port) },
                log = { app.cablegram.data.PairLog.i(it.replace("Cloud stream", "LAN stream")) },
                prefix = "lan",
                keepPath = true,
            ).also { it.start(5 * 60 * 1000, true); lanStreamServer = it }
        }
        return server.register(url, emptyMap())
    }

    /** A local URL for a cloud copy that needs a header LibVLC cannot send (Google Drive); see [CloudStreamServer]. */
    private fun cloudStreamUrl(url: String, headers: Map<String, String>): String? {
        val server = synchronized(this) {
            cloudStreamServer ?: CloudStreamServer(log = { app.cablegram.data.PairLog.i(it) }).also { it.start(5 * 60 * 1000, true); cloudStreamServer = it }
        }
        return server.register(url, headers)
    }

    override fun onCleared() {
        castApp?.unbindLaunchHandler(castLaunchHandler)
        castApp?.mediaSession?.onControl = null
        castApp?.mediaSession?.stop()
        cloudStreamServer?.stop()
        lanStreamServer?.stop()
        commandDelivery.stop()
        // The process may outlive this screen: release Telegram's database for the next one (still signed in).
        telegram.close()
        super.onCleared()
    }

    private fun handleCommand(command: TvCommand, account: AccountCredential) {
        command.validationError()?.let { finishCommand(command.id, it); return }
        // Answered whatever the screen: the proxy panel can be open over any of them, and the viewer confirms it there.
        if (command.command == app.cablegram.telegram.ProxyTransfer.COMMAND) {
            fun arg(key: String) = (command.payload[key] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
            val opened = TvProxyRequests.receive(arg(app.cablegram.telegram.ProxyTransfer.ARG_REQUEST), arg(app.cablegram.telegram.ProxyTransfer.ARG_SEALED))
            finishCommand(command.id, if (opened) null else "no_proxy_request")
            return
        }
        if (!screen.acceptsCommandPolling() || isDemoMode) {
            finishCommand(command.id, "screen_unavailable")
            return
        }
        if (screen !is ScreenState.ProfilePicker && account.token != token) {
            finishCommand(command.id, "inactive_account")
            return
        }
        if (command.command == "play" && command.payload.containsKey("videoId")) {
            // Starting a title requires an already selected/unlocked profile.
            // Never acknowledge a title merely stored for future profile selection.
            if (screen is ScreenState.ProfilePicker || activeProfileId == null) {
                val previousHeld = castHold.command
                if (screen is ScreenState.ProfilePicker && castHold.hold(command, deviceIdOf(account.token))) {
                    previousHeld?.takeIf { it.id != command.id }?.let { finishCommand(it.id, "superseded") }
                    castArrivalJobs.remove(command.id)?.cancel()
                    castArrivals.remove(command.id)
                    val oldTitle = remoteTitleCommand
                    if (oldTitle != null) finishRemoteTitle("superseded")
                    val title = (command.payload["title"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.take(160)
                        ?: uiText(R.string.ui_this_title_b588b8)
                    val sender = (command.payload["senderName"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.take(80)
                        ?: uiText(R.string.ui_your_phone_807163)
                    castPickerBanner = uiText(R.string.ui_wants_to_play_choose_who_s_watching_dbc0ba, sender, title)
                    return
                }
                // This hint is part of an authenticated server command, not Cast customData. It only
                // grants a bounded opportunity for matching LOAD to arrive; it never authorizes play.
                val signalWait = castSignalWaitMs(command, System.currentTimeMillis())
                if (screen is ScreenState.ProfilePicker && signalWait != null) {
                    if (castArrivals.containsKey(command.id)) return
                    castArrivals[command.id] = command to account
                    castArrivalJobs[command.id] = viewModelScope.launch {
                        delay(signalWait)
                        finishCommand(command.id, if ((command.expiresAtMs ?: 0) <= System.currentTimeMillis()) "expired" else "profile_required")
                    }
                    return
                }
                finishCommand(command.id, "profile_required")
                return
            }
            val videoId = command.payload["videoId"]?.jsonPrimitive?.content
            val cached = findRemoteTitle(cachedVideos, videoId)
            if (cached != null) {
                startRemoteTitle(command, cached)
                return
            }
            // The library only refreshes while it is on screen, so a title the phone imported during
            // playback is not cached yet. Refresh once before rejecting it as unavailable.
            val currentToken = token
            if (currentToken == null) {
                finishCommand(command.id, "title_unavailable")
                return
            }
            viewModelScope.launch {
                runCatching { api.getVideos(currentToken, lanToken, activeProfileId).videos }
                    .onSuccess { if (token == currentToken) cachedVideos = it }
                val video = findRemoteTitle(cachedVideos, videoId)
                if (video == null || token != currentToken || !screen.acceptsCommandPolling()) {
                    finishCommand(command.id, "title_unavailable")
                } else {
                    startRemoteTitle(command, video)
                }
            }
        } else if (screen is ScreenState.Player) {
            playerCommands.add(command)
        } else if (screen is ScreenState.Resolving && command.command == "stop") {
            cancelResolving()
            finishCommand(command.id)
        } else if (screen !is ScreenState.Resolving && command.command in setOf("move", "select")) {
            navCommands.add(command)
        } else {
            finishCommand(command.id, "not_applicable")
        }
    }

    private fun startRemoteTitle(command: TvCommand, video: Video) {
        finishRemoteTitle("superseded")
        play(video, holdForClip = false)
        remoteTitleCommand = command.id to video.id
    }

    private fun finishCommand(id: String, reason: String? = null) {
        if (castHold.command?.id == id) {
            castHold.clear(); pendingCastLaunch = null; castPickerBanner = null
        }
        castArrivals.remove(id)
        castArrivalJobs.remove(id)?.cancel()
        commandJournal.finish(id, reason)
        playerCommands.remove(id)
        navCommands.remove(id)
    }

    private fun finishRemoteTitle(reason: String? = null) {
        val pending = remoteTitleCommand ?: return
        remoteTitleCommand = null
        finishCommand(pending.first, reason)
    }

    fun remotePlaybackResult(videoId: String, reason: String?) {
        if (reason != null) castApp?.mediaSession?.stop(com.google.android.gms.cast.MediaStatus.IDLE_REASON_ERROR)
        if ((screen as? ScreenState.Player)?.video?.id == videoId && remoteTitleCommand?.second == videoId) finishRemoteTitle(reason)
    }

    fun consumePlayerCommand(id: String, reason: String?) { finishCommand(id, reason) }
    fun consumeNavCommand(id: String, reason: String?) { finishCommand(id, reason) }

    /**
     * Checks for new personal-library items without replacing ScreenState.Library.
     * Stable grid keys and the remembered grid state retain the user's tile focus and scroll anchor.
     */
    private fun startLibrarySync() {
        if (isDemoMode) return
        if (librarySyncJob?.isActive == true) return
        librarySyncJob = viewModelScope.launch {
            var lastSignature: String? = null
            var lastEtag: String? = null
            while (true) {
                withTimeoutOrNull(LIBRARY_SYNC_MS) { libraryWake.receive() }
                if (screen !is ScreenState.Library) return@launch
                val currentToken = token ?: return@launch
                runCatching { api.getVideosIfChanged(currentToken, lanToken, activeProfileId, lastEtag) }
                    .onSuccess { fetch ->
                        // 304: nothing changed, so the list stays as it is.
                        if (fetch is CablegramApi.LibraryFetch.Changed) {
                            lastEtag = fetch.etag
                            val latest = fetch.library.videos
                            // Cheap staleness check first: a full structural equals of the
                            // library every cycle costs O(n) object-graph compares on the
                            // main thread and thrashes low-memory TVs (ANR 4b063625).
                            val signature = librarySyncSignature(latest)
                            if (signature != lastSignature) {
                                lastSignature = signature
                                cachedVideos = latest
                                libraryVideos = latest
                            }
                        }
                        // Network is up again — drain any queued offline progress (R-3).
                        flushProgressQueue()
                    }
                    .onFailure { error -> if (error.isUnauthorized()) onSessionUnauthorized(currentToken) }
            }
        }
    }

    private fun Throwable.isUnauthorized() = (this as? ApiException)?.statusCode == 401

    /** 4xx other than auth/timeouts/rate limits: retrying the same request cannot succeed. */
    private fun Throwable.isPermanentRejection(): Boolean {
        val code = (this as? ApiException)?.statusCode ?: return false
        return code in 400..499 && code != 401 && code != 408 && code != 429
    }

    /** Spec 004 US5: the phone deleted the title (410 media_deleted) while it was playing. */
    private fun onMediaDeleted(videoId: String) {
        cachedVideos = cachedVideos.filter { it.id != videoId }
        if ((screen as? ScreenState.Player)?.video?.id != videoId) return
        telegram.releasePlayback()
        failedPlaybackVideo = null
        screen = ScreenState.Error(title = uiText(R.string.ui_this_video_was_deleted_1ddf86), message = uiText(R.string.ui_it_was_removed_from_your_library_on_the_phone_5bd088), canGoBack = true)
    }

    private fun onProfileGone() {
        if (activeProfileId == null) return
        PairLog.w("Active profile rejected (403); back to the profile picker")
        activeProfileId = null
        screen = ScreenState.Loading
        viewModelScope.launch { loadProfiles() }
    }

    /**
     * The control plane rejected this TV's token (revoked from the phone, or expired). Before this,
     * background calls swallowed the 401, so a removed TV kept playing and browsing from cache.
     */
    private fun onSessionUnauthorized(rejectedToken: String) {
        if (token != rejectedToken) return
        PairLog.w("TV session rejected (401); signing this session out")
        token = null // also stops the player's dispose-time progress write from re-entering here
        stopCommandDelivery()
        val rejectedSession = sessionId
        activeProfileId = null
        screen = ScreenState.Loading
        viewModelScope.launch {
            rejectedSession?.let { id -> forgetAccount(accountCredentials.firstOrNull { it.sessionId == id } ?: AccountCredential(id, rejectedToken)) }
            loadProfiles()
        }
    }

    /**
     * CAB-37: the TV signed out only when the library sync or playback progress got a 401, so a removed TV stayed
     * signed in while paused, on a live channel, on the profile picker or in Settings. While the app is in the
     * foreground every stored account is checked on return and then every [SESSION_CHECK_MS].
     */
    private fun startSessionWatch() {
        viewModelScope.launch {
            ProcessLifecycleOwner.get().lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    checkSessions()
                    delay(SESSION_CHECK_MS)
                }
            }
        }
    }

    private suspend fun checkSessions() {
        if (isDemoMode) return
        for (account in authStore.getAccounts()) {
            val check = runCatching { api.checkSession(account.token) }
            val failure = check.exceptionOrNull()
            if (failure is CancellationException) throw failure
            // Offline, 5xx or 503 revocation_check_unavailable: not a verdict, so the TV stays as it is.
            if (failure?.isUnauthorized() == true) onAccountRejected(account)
            // Language can change on the phone while the picker or player is already open.
            // Keep selection, PIN prompts and playback intact; update only known profiles.
            val languages = check.getOrNull()
            if (!languages.isNullOrEmpty()) {
                profiles = profiles.map { profile ->
                    languages[profile.id]?.let { profile.copy(uiLanguage = it) } ?: profile
                }
            }
        }
    }

    private suspend fun onAccountRejected(account: AccountCredential) {
        if (account.token == token) {
            onSessionUnauthorized(account.token)
            return
        }
        // Another household on this TV: the one in use keeps going, the removed one disappears from the picker.
        PairLog.w("A TV account was rejected (401); removing it")
        val gone = profileAccounts.filterValues { it.sessionId == account.sessionId }.keys
        forgetAccount(account)
        if (authStore.getAccounts().isEmpty()) {
            onSessionUnauthorized(token ?: return)
            return
        }
        profiles = profiles.filterNot { it.id in gone }
        gone.forEach(profileAccounts::remove)
        accountCredentials = authStore.getAccounts()
        when {
            screen !is ScreenState.ProfilePicker && screen !is ScreenState.SessionActions -> Unit
            profiles.isEmpty() -> loadProfiles()
            screen is ScreenState.ProfilePicker -> screen = ScreenState.ProfilePicker(profiles)
            else -> screen = ScreenState.SessionActions(profiles)
        }
    }

    /**
     * The account was already on this TV and paired again (for example with the phone after a Telegram sign-in): the
     * server replaced its old sign-in, whose token now fails. Drop that one here first, handing its Telegram session to
     * the new sign-in, so the 401 doesn't treat it as a removed account and wipe Telegram.
     */
    private suspend fun replaceSameHousehold(account: AccountCredential) {
        val household = extractHouseholdIdFromToken(account.token) ?: return
        for (old in authStore.getAccounts()) {
            if (old.sessionId == account.sessionId || extractHouseholdIdFromToken(old.token) != household) continue
            telegram.transferOwnership(old.sessionId, account.sessionId)
            val profileIds = profileAccounts.filterValues { it.sessionId == old.sessionId }.keys
            progressQueue.forgetAccount(old.sessionId, profileIds)
            commandJournal.forgetAccount(old.sessionId)
            authStore.removeAccount(old.sessionId)
            PairLog.i("Same account paired again: replaced its old sign-in on this TV")
        }
    }

    /**
     * CAB-37: an account revoked or removed from this TV leaves nothing of its own here: its credential, unsent
     * progress, remote-command journal, the offline pairing PIN, and its own Telegram session (#219).
     */
    private suspend fun forgetAccount(account: AccountCredential) {
        val profileIds = profileAccounts.filterValues { it.sessionId == account.sessionId }.keys
        authStore.removeAccount(account.sessionId)
        progressQueue.forgetAccount(account.sessionId, profileIds)
        commandJournal.forgetAccount(account.sessionId)
        telegram.forgetAccount(account.sessionId)
        if (authStore.getAccounts().isEmpty()) {
            telegram.signOutAndWipe()
            forgetAllAccountData()
        }
    }

    /** No account is left on this TV: drop every account's local data (CAB-37). */
    private fun forgetAllAccountData() {
        progressQueue.clearAll()
        channelPosters.clear()
        commandJournal.forgetAll()
    }

    private fun playbackError(error: Exception): String = when {
        (error as? ApiException)?.statusCode == 409 ->
            uiText(R.string.ui_this_video_s_source_changed_on_your_phone_open_cablegr_d12a5c)
        else -> error.userMessage()
    }

    private fun Exception.userMessage(): String = message ?: uiText(R.string.ui_check_the_backend_address_and_network_connection_1548f3)

    init {
        // Last in the class: the watch can start checking at once, and everything it uses is set up by now.
        startSessionWatch()
    }

    private companion object {
        // New phone imports appear within a few seconds without re-fetching the
        // whole catalog and device list every two seconds.
        const val LIBRARY_SYNC_MS = 5_000L
        const val SWITCH_POLL_MS = 5_000L
        /** How soon a removed TV signs out on any screen while Cablegram is open (CAB-37). */
        const val SESSION_CHECK_MS = 30_000L
    }
}
