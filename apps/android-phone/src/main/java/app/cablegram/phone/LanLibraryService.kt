package app.cablegram.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class LanLibraryService : Service() {
    private var server: LanLibraryServer? = null
    /** Plain HTTP on 127.0.0.1 only, for the relay tunnel; the LAN listener ([server]) is TLS (CAB-48). */
    private var loopbackServer: LanLibraryServer? = null
    private var credentials: LanCredentials? = null
    private var nsdManager: NsdManager? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var revocationJob: Job? = null
    private var relay: RelayTunnel? = null
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private var approvals: ApprovalWatcher? = null
    private var telegramApprovals: TelegramTvApprovalWatcher? = null
    @Volatile private var lastNotifiedAt = 0L
    @Volatile private var relayText: String? = null
    /** Another app holds the LAN port, so TVs on this Wi-Fi can't stream directly; the notification says so. */
    @Volatile private var lanPortBlocked = false
    private val lifetime = LanLibraryLifetime(BuildConfig.LAN_IDLE_TIMEOUT_MS, android.os.SystemClock::elapsedRealtime)
    private var lifetimeJob: Job? = null
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val store = PairingStore(this)
        if (store.tvs.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (lifetimeJob == null) {
            val app = application as PhoneApplication
            lifetime.appForeground(app.foreground.value)
            serviceScope.launch { app.foreground.collect(lifetime::appForeground) }
            serviceScope.launch { CastSession.state.collect { postNotification() } }
            lifetimeJob = serviceScope.launch(Dispatchers.Main) {
                while (isActive) {
                    delay(minOf(10_000L, BuildConfig.LAN_IDLE_TIMEOUT_MS / 10).coerceAtLeast(100L))
                    if (lifetime.shouldStop(CastSession.state.value != null)) {
                        PairLog.i("LAN library stopped after background idle")
                        stopSelf()
                        break
                    }
                }
            }
        }
        runCatching {
            // Serving the library to paired TVs is a connection to another device, not a data sync: dataSync is also
            // capped at about 6 hours a day from Android 15, after which the system stops the service.
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification())
            }
        }
        if (credentials == null) {
            runCatching {
                val client = CatalogClient(store.apiBaseUrl, store)
                val passes = PrivatePassVerifier(verify = { pass ->
                    store.accountToken?.let { token -> kotlinx.coroutines.runBlocking { client.verifyLanPass(token, pass) } }
                })
                val accepted = LanCredentials(LanCapabilityVerifier(verify = { capability ->
                    store.accountToken?.let { token -> kotlinx.coroutines.runBlocking { client.verifyLanCapability(token, capability) } }
                })).apply { sync(store.tvs) }
                val library = LibraryStore(this)
                val commands = CommandQueue(this)
                val telegram = if (PhoneTelegram.configured) {
                    val removed = RemovedTelegramSources(client, store)
                    PhoneTelegramMedia(
                        this,
                        isRemoved = removed::contains,
                        chatId = { store.accountToken?.let { client.telegramLink(it)?.chatId } },
                        onProblem = { stage, connection, error ->
                            app.cablegram.phone.diagnostics.TelegramStreamProblems.report(this, stage, connection, error)
                        },
                    )
                } else null
                val links = LanStreamLinks()
                fun listener(hostname: String?, port: Int) = LanLibraryServer(
                    library, commands, accepted, privatePasses = passes, telegram = telegram, links = links,
                    hostname = hostname, port = port, acceptQueryToken = hostname == "127.0.0.1",
                    onTvRequest = lifetime::tvRequest, onStreamStarted = lifetime::streamStarted, onStreamFinished = lifetime::streamFinished,
                )
                // The relay tunnel has a listener of its own on a free port, so TVs still reach this phone through the
                // relay when the LAN listener can't start.
                val local = listener("127.0.0.1", 0)
                local.start()
                loopbackServer = local
                credentials = accepted
                startRevocationWatch()
                startRelay(store, local.listeningPort)
                startLanListener { listener(null, LanLibraryServer.PORT) }
                PrivateApprovals.deleteLegacyChannel(this)
            }.onFailure { PairLog.e("LAN library failed to start", it) }
        } else {
            // start() is also called after pairing and after a TV is removed (CAB-37). Keep the live server in step
            // with PairingStore: a removed TV is refused from now on, with no restart.
            credentials?.sync(store.tvs)
        }
        // These talk to the control plane only, so they run even when the library server above could not start: otherwise a TV waits for a Telegram approval or password that the phone is never asked for.
        // T075 / R-5: private-playback approvals, surfaced only when the TV asks.
        if (approvals == null) approvals = ApprovalWatcher(this, serviceScope).also { it.start() }
        // Spec 004 US2: sign paired TVs in to the household's Telegram.
        if (telegramApprovals == null) telegramApprovals = TelegramTvApprovalWatcher(this, serviceScope).also { it.start() }
        return START_NOT_STICKY
    }

    /**
     * CAB-48: TVs reach the LAN listener over TLS only, and pin this phone's certificate. Its port is fixed, and another
     * app may hold it (a second Cablegram build does), so this keeps trying until it is free.
     */
    private fun startLanListener(create: () -> LanLibraryServer) {
        serviceScope.launch(Dispatchers.Main.immediate) {
            retryUntilStarted(LAN_PORT_RETRY_MS, onFailed = { error ->
                PairLog.e("LAN library failed to start", error)
                lanPortBlocked = error is java.net.BindException
                postNotification()
            }) {
                val http = create()
                http.makeSecure(LanTlsIdentity.load().serverSocketFactory(), null)
                runCatching { http.start() }.onFailure { runCatching { http.stop() } }.getOrThrow()
                server = http
            }
            if (lanPortBlocked) {
                lanPortBlocked = false
                PairLog.i("LAN library started after its port became free")
                postNotification()
            }
            runCatching { advertise() }.onFailure { PairLog.e("LAN library could not be advertised", it) }
        }
    }

    /**
     * R-2: while serving, periodically ask the control plane which household
     * devices are revoked and drop their capabilities live, precisely mapped
     * via each TV's stored device id. Failure/OFFLINE keeps the last known
     * state; server-side JWT enforcement remains the authoritative gate.
     */
    private fun startRevocationWatch() {
        revocationJob?.cancel()
        revocationJob = serviceScope.launch {
            val store = PairingStore(this@LanLibraryService)
            val client = CatalogClient(store.apiBaseUrl, store)
            while (isActive) {
                val token = store.accountToken
                val accepted = credentials
                if (!token.isNullOrBlank() && accepted != null) {
                    runCatching {
                        // By device id, so a TV already removed from the store is still refused (CAB-37).
                        client.fetchRevokedDeviceIds(token).forEach(accepted::revokeDevice)
                    }
                }
                delay(60_000)
            }
        }
    }

    /** Spec 003: keep this phone reachable through the relay when the TV can't reach it directly. */
    private fun startRelay(store: PairingStore, localPort: Int) {
        val availability = RelayAvailability { server -> CatalogClient(server).serverCapabilities() }
        val tunnel = RelayTunnel(
            relayUrl = { availability.url(store.apiBaseUrl) },
            accountToken = { store.accountToken },
            phoneDeviceId = { store.phoneDeviceId },
            networkType = { RelayConsent.networkType(this) },
            admit = { network -> RelayConsent.admit(this, store, network) },
            onActivity = { active, bytes, network -> updateRelayNotification(active, bytes, network) },
            onStreamStarted = lifetime::streamStarted, onStreamFinished = lifetime::streamFinished,
            localPort = localPort,
        )
        relay = tunnel
        tunnel.start()
        val manager = getSystemService(android.net.ConnectivityManager::class.java)
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                RelayConsent.networkChanged(this@LanLibraryService, store)
                tunnel.networkChanged()
            }
            override fun onLost(network: android.net.Network) {
                RelayConsent.networkChanged(this@LanLibraryService, store)
                tunnel.networkChanged()
            }
        }
        networkCallback = callback
        runCatching { manager?.registerDefaultNetworkCallback(callback) }
    }

    private var relayStreamStartBytes = 0L

    /** While relaying, the ongoing notification says so and how much was sent (mobile data called out). */
    private fun updateRelayNotification(active: Int, bytes: Long, network: String) {
        val now = System.currentTimeMillis()
        if (active > 0 && now - lastNotifiedAt < 2_000) return
        lastNotifiedAt = now
        if (active == 0) relayStreamStartBytes = bytes
        val sentMb = (bytes - relayStreamStartBytes) / (1024 * 1024)
        relayText = when {
            active == 0 -> null
            network == "cellular" -> "Streaming via relay · $sentMb MB of mobile data"
            else -> "Streaming via relay · $sentMb MB"
        }
        postNotification()
    }

    private fun postNotification() {
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification()) }
    }

    override fun onDestroy() {
        approvals?.stop()
        approvals = null
        telegramApprovals?.stop()
        telegramApprovals = null
        relay?.stop()
        relay = null
        networkCallback?.let { cb -> runCatching { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        revocationJob?.cancel()
        serviceScope.cancel()
        registration?.let { runCatching { nsdManager?.unregisterService(it) } }
        runCatching { server?.stop() }
        server = null
        runCatching { loopbackServer?.stop() }
        loopbackServer = null
        credentials = null
        multicastLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        multicastLock = null
        super.onDestroy()
    }

    private fun advertise() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("cablegram-advertise").apply {
            setReferenceCounted(false)
            acquire()
        }
        val manager = getSystemService(NSD_SERVICE) as NsdManager
        nsdManager = manager
        val info = NsdServiceInfo().apply {
            serviceName = LanLibraryServer.NSD_NAME
            serviceType = LanLibraryServer.NSD_TYPE
            port = LanLibraryServer.PORT
            // No credential here: TXT records are readable by anything on the network, and no client reads one (CAB-37).
            localIpv4()?.let { setAttribute("ip", it) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registration = listener
        manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    /**
     * The one ongoing notification: the library's status, or — while this phone
     * has something playing on the TV — a remote for it.
     */
    private fun notification(): Notification {
        val ui = this.deviceLanguageResources()
        val channelId = "lan_library"
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(channelId, ui.getString(R.string.ui_library_on_tv_11874a), NotificationManager.IMPORTANCE_LOW))
        val relay = relayText
        val cast = CastSession.state.value
        val builder = Notification.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_stat_cablegram)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        if (cast == null) {
            return builder
                .setContentTitle(if (relay != null) ui.getString(R.string.ui_cablegram_is_streaming_to_your_tv_953537) else ui.getString(R.string.ui_cablegram_library_is_on_your_tv_f2b773))
                .setContentText(relay ?: ui.getString(
                    if (lanPortBlocked) R.string.ui_lan_port_blocked
                    else R.string.ui_same_wi_fi_streams_directly_elsewhere_cablegram_can_us_8633be,
                ))
                .apply { if (relay == null && lanPortBlocked) setStyle(Notification.BigTextStyle().bigText(ui.getString(R.string.ui_lan_port_blocked))) }
                .setContentIntent(PhoneActivity.openIntent(this))
                .addAction(Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    ui.getString(R.string.ui_stop_cae7d5),
                    PendingIntent.getService(
                        this, 0, Intent(this, LanLibraryService::class.java).setAction(ACTION_STOP),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                ).build())
                .build()
        }
        fun action(icon: Int, label: String, name: String) = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, icon),
            label,
            PendingIntent.getBroadcast(
                this, name.hashCode(), Intent(this, CastRemoteReceiver::class.java).setAction(name),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).build()
        return builder
            .setContentTitle(cast.title)
            .setContentText(listOfNotNull((if (cast.paused) ui.getString(R.string.ui_paused_on_a7fb4a) else ui.getString(R.string.ui_playing_on_d56a8e)) + cast.tvName, relay).joinToString(" · "))
            .setContentIntent(PhoneActivity.openIntent(this, PhoneTab.Remote))
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(android.R.drawable.ic_media_rew, ui.getString(R.string.ui_back_seconds_fa7e12, (CastRemoteReceiver.SEEK_SECONDS).toString()), CastRemoteReceiver.ACTION_REWIND))
            .addAction(
                if (cast.paused) action(android.R.drawable.ic_media_play, ui.getString(R.string.ui_resume_d640c7), CastRemoteReceiver.ACTION_TOGGLE)
                else action(android.R.drawable.ic_media_pause, ui.getString(R.string.ui_pause_858e4b), CastRemoteReceiver.ACTION_TOGGLE),
            )
            .addAction(action(android.R.drawable.ic_media_ff, ui.getString(R.string.ui_forward_seconds_55855b, (CastRemoteReceiver.SEEK_SECONDS).toString()), CastRemoteReceiver.ACTION_FORWARD))
            .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, ui.getString(R.string.ui_stop_cae7d5), CastRemoteReceiver.ACTION_STOP))
            .setStyle(Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val LAN_PORT_RETRY_MS = 15_000L
        private const val ACTION_STOP = "app.cablegram.phone.STOP_LAN_LIBRARY"

        fun start(context: Context) {
            val intent = Intent(context, LanLibraryService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LanLibraryService::class.java))
        }
    }
}

/** Runs [start] until it succeeds, waiting [retryMs] in between. [onFailed] is called for the first failure only. */
internal suspend fun retryUntilStarted(retryMs: Long, onFailed: (Throwable) -> Unit, start: () -> Unit) {
    var failed = false
    while (true) {
        val error = runCatching(start).exceptionOrNull() ?: return
        if (!failed) onFailed(error)
        failed = true
        delay(retryMs)
    }
}

internal fun localIpv4Addresses(): List<String> {
    val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
    val found = mutableListOf<String>()
    for (nic in interfaces) {
        if (!nic.isUp || nic.isLoopback) continue
        for (address in nic.inetAddresses) {
            if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                address.hostAddress?.let(found::add)
            }
        }
    }
    return found.distinct()
}

internal fun localIpv4(): String? = localIpv4Addresses().firstOrNull()
