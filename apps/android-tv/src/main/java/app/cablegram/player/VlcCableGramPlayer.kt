package app.cablegram.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import app.cablegram.BuildConfig

/**
 * libvlc-android only supports a single [LibVLC] instance per process — creating and releasing
 * it repeatedly leaves native singletons (audio output, vout, media discovery) in a bad state,
 * which then breaks every subsequent playback. Create it once and never release it here.
 */
object VlcEngine {
    private var instance: LibVLC? = null
    private var builtLook: List<String>? = null

    /**
     * The engine for the subtitle look saved now. VLC reads the look of the subtitles it draws (embedded tracks) only
     * when an engine starts, so a changed look builds a new one. Each player holds its own reference to the engine it
     * plays on (see [VlcCableGramPlayer]), so the one replaced here lives on until its last player is released.
     */
    @Synchronized
    fun get(context: Context): LibVLC {
        val look = lookOptions(context)
        instance?.takeIf { look == builtLook }?.let { return it }
        instance?.release()
        return build(context, look).also { instance = it; builtLook = look }
    }

    /** Whether [engine] draws with the look saved now. */
    @Synchronized
    fun isCurrent(engine: LibVLC, context: Context): Boolean = engine === instance && lookOptions(context) == builtLook

    private fun lookOptions(context: Context): List<String> = SubtitleStyleStore(context).load()?.vlcOptions().orEmpty()

    private fun build(context: Context, look: List<String>): LibVLC = LibVLC(
        context.applicationContext,
        arrayListOf<String>().apply {
            addAll(listOf(
                "--ipv4",
                "--no-sub-autodetect-file",
                "--avcodec-hw=mediacodec",
                "--rate=1",
                "--network-caching=1500",
            ))
            debugProp("debug.cablegram.dav1dframes").toIntOrNull()?.let {
                add("--dav1d-thread-frames=$it")
                android.util.Log.i("CGEXP", "dav1d-thread-frames=$it")
            }
            // LibVLC writes the stream URL to logcat (even at its default level, when opening fails). A URL from the
            // phone no longer carries the TV's capability (CAB-44), but its short-lived link still plays that title.
            if (BuildConfig.VLC_VERBOSE) add("--verbose=2") else addAll(listOf("--quiet", "--verbose=-1"))
            // The look of subtitles VLC draws (embedded tracks), from the profile last played (#241). Cablegram
            // subtitles are drawn by the app and follow changes at once.
            addAll(look)
        },
    )
}

private const val SETTLE_TICK_MS = 250L
/** Playback stays held at least this long after a seek, so the first pictures are not gray. */
private const val SETTLE_MIN_HOLD_MS = 700L
/** Waiting for the stream to buffer again is never worth more than this. */
private const val SETTLE_MAX_HOLD_MS = 15_000L
/** The spinner never stays longer than this, even when the decoder never becomes clean. */
private const val SETTLE_MAX_TOTAL_MS = 22_000L
private const val SETTLE_SAMPLE_MS = 1_000L
private const val HEALTH_SAMPLE_MS = 1_000L
/** Pictures that must be displayed in a clean sample (about a third of a second of film). */
private const val SETTLE_MIN_PICTURES = 8
/** A slow source (Telegram far from the start) can take a minute after a seek: keep the spinner until pictures move. */
private const val SETTLE_GIVE_UP_MS = 120_000L

/** What the screen and media session tell apart: starved (under 50 %), filling, or full. */
internal fun bufferingLevel(percent: Float): Int = when {
    percent >= 100f -> 2
    percent >= 50f -> 1
    else -> 0
}

class VlcCableGramPlayer(context: Context) : CableGramPlayer {
    private val appContext = context.applicationContext
    // Replaced together when the subtitle look changes (see [applySubtitleLook]); the player keeps its engine alive.
    private var libVlc = VlcEngine.get(context).also { it.retain() }
    private var mediaPlayer = MediaPlayer(libVlc)
    private val videoLayout = VLCVideoLayout(context)
    private val eventFlow = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 64)
    private val settlingState = MutableStateFlow(false)
    override val isSettling: StateFlow<Boolean> = settlingState.asStateFlow()
    private val strugglingState = MutableStateFlow(false)
    override val isStruggling: StateFlow<Boolean> = strugglingState.asStateFlow()
    private val decodeHealth = DecodeHealth()
    private val healthTick = object : Runnable {
        override fun run() { healthStep() }
    }
    /** The last buffering level reported (see [bufferingLevel]); VLC sends dozens of Buffering events per seek. */
    private var reportedBufferingLevel = -1
    private var availableAudioTracks: List<PlayerTrack> = emptyList()
    private var availableSubtitleTracks: List<PlayerTrack> = emptyList()
    private var selectedAudioTrackId: Int? = null
    private var requestedSubtitleTrackId: Int? = null
    private var currentUrl: String? = null
    private var currentHeaders: Map<String, String> = emptyMap()
    private var currentSubtitles: List<app.cablegram.data.SmartSubtitle> = emptyList()
    /**
     * Cablegram subtitles are drawn by the app over the video, not by LibVLC, so the profile's subtitle look applies
     * to them at once (#241). They are listed after VLC's own tracks with ids from [SMART_TRACK_BASE]; while one is
     * showing, VLC's subtitles are off.
     */
    private var smartCues: List<List<SubtitleCue>> = emptyList()
    private var overlayIndex: Int? = null
    private var pendingSeekMs: Long? = null
    private var startedOnce = false
    private var viewsAttached = false
    private var playWhenAttached = false
    private var resumeAfterSeek = true
    private var playbackRate = 1.0f
    private val playedClock = PlayedClock()
    private var aspectRatioMode = PlayerAspectRatio.FIT
    private var audioDelayMs = 0L
    private var subtitleDelayMs = 0L

    // ---- Settling after a seek: hold playback until the picture is clean, so no gray or frozen frames show ----
    private val handler = Handler(Looper.getMainLooper())
    private var settling = false
    private var settleStartedAt = 0L
    private var settleResume = false
    private var settleResumed = false
    private var settleBuffered = false
    private var settleSampleAt = 0L
    private var settleLost = 0
    private var settleCorrupt = 0
    private var settleShownAtStart = 0
    private var settleSampleTime = -1L
    private var settleShown = 0
    private var settleOnFirstPlaying = false
    private var pauseOnFirstPlaying = false
    /**
     * Where a film reopened for a new subtitle look (see [applySubtitleLook]). VLC reports 0 until its clock moves,
     * which a film kept paused does not do; the screen, the phone and the saved resume point use this meanwhile.
     */
    private var reopenedAtMs: Long? = null
    private var currentSource: PlayerSource? = null
    private val settleTick = object : Runnable {
        override fun run() { settleStep() }
    }

    private val vlcEvents = MediaPlayer.EventListener { event ->
        when (event.type) {
            MediaPlayer.Event.Buffering -> {
                val percent = event.buffering.coerceIn(0f, 100f)
                if (percent < 100f) playedClock.onStall(SystemClock.elapsedRealtime())
                if (settling && percent >= 100f) settleBuffered = true
                val level = bufferingLevel(percent)
                if (level != reportedBufferingLevel) {
                    reportedBufferingLevel = level
                    eventFlow.tryEmit(PlayerEvent.Buffering(percent))
                }
            }
            MediaPlayer.Event.Playing -> {
                startedOnce = true
                playedClock.onPlaying(mediaPlayer.time, SystemClock.elapsedRealtime())
                restorePlaybackSettings()
                restoreTrackSelections()
                refreshTracks()
                flushPendingSeek()
                eventFlow.tryEmit(PlayerEvent.IsPlayingChanged(true))
                handler.removeCallbacks(healthTick)
                handler.postDelayed(healthTick, HEALTH_SAMPLE_MS)
                // Reopened for a new subtitle look while paused: it stays paused.
                if (pauseOnFirstPlaying) {
                    pauseOnFirstPlaying = false
                    settleOnFirstPlaying = false
                    mediaPlayer.pause()
                }
                // Resuming mid-film after a source switch starts on a non-keyframe just like a seek does.
                if (settleOnFirstPlaying) {
                    settleOnFirstPlaying = false
                    beginSettle(resumePlaying = false)
                }
            }
            MediaPlayer.Event.SeekableChanged -> flushPendingSeek()
            MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESDeleted -> refreshTracks()
            // While the player holds playback on purpose, the screen must not show a paused state.
            MediaPlayer.Event.TimeChanged -> {
                if (event.timeChanged > 0 && mediaPlayer.isPlaying) reopenedAtMs = null
                playedClock.onTime(event.timeChanged, SystemClock.elapsedRealtime())
            }
            MediaPlayer.Event.Paused -> {
                playedClock.onHold()
                if (!settling) eventFlow.tryEmit(PlayerEvent.IsPlayingChanged(false))
            }
            MediaPlayer.Event.Stopped -> {
                playedClock.onHold()
                endSettle()
                eventFlow.tryEmit(PlayerEvent.IsPlayingChanged(false))
            }
            MediaPlayer.Event.EndReached -> {
                playedClock.onEnd(mediaPlayer.time, SystemClock.elapsedRealtime(), playbackRate)
                eventFlow.tryEmit(PlayerEvent.Ended)
            }
            MediaPlayer.Event.EncounteredError -> eventFlow.tryEmit(
                PlayerEvent.Fatal("VLC could not open the stream. See logcat (tag: VLC) for details."),
            )
        }
    }

    init {
        mediaPlayer.setEventListener(vlcEvents)
        videoLayout.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.post { ensureViewsAttached() }
            }
            override fun onViewDetachedFromWindow(v: View) {
                if (!viewsAttached) return
                viewsAttached = false
                mediaPlayer.detachViews()
            }
        })
    }

    override val positionMs get() = pendingSeekMs ?: reopenedAtMs ?: mediaPlayer.time
    override val durationMs get() = mediaPlayer.length.takeIf { it > 0 }
    override val playedThroughMs get() =
        pendingSeekMs ?: reopenedAtMs ?: playedClock.playedThroughMs(mediaPlayer.time, SystemClock.elapsedRealtime(), playbackRate)
    override val isPlaying get() = mediaPlayer.isPlaying
    override var volume: Float get() = mediaPlayer.volume / 100f; set(value) { mediaPlayer.setVolume((value.coerceIn(0f, 1f) * 100).toInt()) }
    override val audioTracks get() = availableAudioTracks
    override val subtitleTracks get() = availableSubtitleTracks
    override val embeddedSubtitles get() = availableEmbeddedSubtitles
    override val activeSubtitleTrackId: String?
        get() = overlayIndex?.let { (SMART_TRACK_BASE + it).toString() } ?: mediaPlayer.spuTrack.takeIf { it >= 0 }?.toString()
    override val activeAudioTrackId: String?
        get() = mediaPlayer.audioTrack.takeIf { it >= 0 }?.toString()
    override fun load(source: PlayerSource) {
        currentSource = source
        pauseOnFirstPlaying = false
        reopenedAtMs = null
        currentUrl = source.url
        currentHeaders = source.headers
        // The same title on its other path (LAN ↔ relay) keeps showing the Cablegram subtitle it showed.
        overlayIndex = overlayIndex?.takeIf { source.subtitles == currentSubtitles && it in source.subtitles.indices }
        currentSubtitles = source.subtitles
        smartCues = source.subtitles.map { SubtitleCues.parse(it.content) }
        pendingSeekMs = null
        startedOnce = false
        resumeAfterSeek = true
        playedClock.reset()
        handler.removeCallbacks(settleTick)
        handler.removeCallbacks(healthTick)
        decodeHealth.reset()
        strugglingState.value = false
        settling = false
        settlingState.value = false
        reportedBufferingLevel = -1
        settleOnFirstPlaying = source.startPositionMs > 0
        attachMedia(source.url, source.startPositionMs, source.headers)
        if (viewsAttached) mediaPlayer.play() else playWhenAttached = true
    }
    override fun play() {
        // The viewer asked to play during the post-seek hold: stop holding and play now.
        if (settling) { settleResume = true; settleResumed = true; endSettle() }
        mediaPlayer.play()
    }

    override fun pause() {
        val wasSettling = settling
        if (wasSettling) {
            // Review fix 8: the viewer paused during the hold. It must not be resumed on their behalf, and the
            // screen must show paused. VLC sends no Paused event for a player the hold had already paused.
            settleResume = false
            settleResumed = true
            endSettle()
        }
        mediaPlayer.pause()
        if (wasSettling) eventFlow.tryEmit(PlayerEvent.IsPlayingChanged(false))
    }
    override fun seekTo(positionMs: Long) {
        // A user seek keeps the current play/pause state; only the start-up resume seek autoplays.
        if (startedOnce) resumeAfterSeek = resumeAfterUserSeek(settling, settleResume, mediaPlayer.isPlaying)
        pendingSeekMs = positionMs.coerceAtLeast(0)
        reopenedAtMs = null
        if (!flushPendingSeek()) {
            val url = currentUrl ?: return
            if (startedOnce && !mediaPlayer.isSeekable) {
                val restartAt = pendingSeekMs ?: 0L
                pendingSeekMs = null
                attachMedia(url, restartAt, currentHeaders)
                if (viewsAttached) mediaPlayer.play() else playWhenAttached = true
            }
        }
    }
    override fun selectSubtitle(trackId: String?) {
        val id = trackId?.toIntOrNull()
        val smart = id?.let { smartIndexOf(it) }
        overlayIndex = smart
        requestedSubtitleTrackId = if (smart != null) null else id
        mediaPlayer.setSpuTrack(if (smart != null) -1 else id ?: -1)
        // A track from the file picked after the look changed: it is drawn with the new look.
        handler.removeCallbacks(lookCheck)
        if (smart == null && id != null) handler.postDelayed(lookCheck, LOOK_CHECK_DELAY_MS)
    }

    private val lookCheck = Runnable { applySubtitleLook() }

    /**
     * VLC draws a subtitle from the file with the look its engine started with (#241). When that look has changed and
     * such a subtitle is showing, the film reopens on an engine with the new look at the same place, keeping its
     * tracks, delays and pause; it takes about as long as a seek. Otherwise nothing changes until the next film.
     */
    override fun applySubtitleLook() {
        if (released || !startedOnce || VlcEngine.isCurrent(libVlc, appContext) || !showsTextFromFile()) return
        val source = currentSource ?: return
        val position = pendingSeekMs ?: mediaPlayer.time.coerceAtLeast(0)
        val paused = !(mediaPlayer.isPlaying || (settling && settleResume))
        val old = mediaPlayer
        val oldEngine = libVlc
        old.setEventListener(null)
        if (viewsAttached) {
            viewsAttached = false
            old.detachViews()
        }
        old.stop()
        old.release()
        oldEngine.release()
        libVlc = VlcEngine.get(appContext).also { it.retain() }
        mediaPlayer = MediaPlayer(libVlc).also { it.setEventListener(vlcEvents) }
        load(source.copy(url = currentUrl ?: source.url, headers = currentHeaders, startPositionMs = position, subtitles = currentSubtitles))
        pauseOnFirstPlaying = paused
        reopenedAtMs = position
        ensureViewsAttached()
    }

    private fun showsTextFromFile(): Boolean {
        if (overlayIndex != null) return false
        val id = mediaPlayer.spuTrack.takeIf { it >= 0 } ?: return false
        return availableEmbeddedSubtitles.firstOrNull { it.id == id }?.text ?: true
    }
    override fun updateSmartSubtitles(subtitles: List<app.cablegram.data.SmartSubtitle>) {
        if (released || subtitles == currentSubtitles) return
        currentSubtitles = subtitles
        smartCues = subtitles.map { SubtitleCues.parse(it.content) }
        // A removed subtitle stops showing; the screen chooses again by label for a new or changed one.
        if ((overlayIndex ?: -1) >= subtitles.size) overlayIndex = null
        refreshTracks()
    }
    override fun overlaySubtitleText(): String {
        val cues = overlayIndex?.let(smartCues::getOrNull) ?: return ""
        // A positive delay shows subtitles later, as VLC's spu delay does.
        return SubtitleCues.textAt(cues, mediaPlayer.time - subtitleDelayMs)
    }
    private fun smartIndexOf(trackId: Int): Int? = (trackId - SMART_TRACK_BASE).takeIf { it in currentSubtitles.indices }
    override fun selectAudio(trackId: String?) {
        selectedAudioTrackId = trackId?.toIntOrNull()
        selectedAudioTrackId?.let(mediaPlayer::setAudioTrack)
    }

    override fun setPlaybackSpeed(rate: Float) {
        playbackRate = rate.coerceIn(0.25f, 4f)
        mediaPlayer.rate = playbackRate
    }

    override fun setAspectRatio(mode: PlayerAspectRatio) {
        aspectRatioMode = mode
        applyAspectRatio()
    }

    override fun setAudioDelayMs(delayMs: Long) {
        audioDelayMs = delayMs
        mediaPlayer.audioDelay = delayMs * 1_000L
    }

    override fun setSubtitleDelayMs(delayMs: Long) {
        subtitleDelayMs = delayMs
        mediaPlayer.spuDelay = delayMs * 1_000L
    }
    override fun events(): Flow<PlayerEvent> = eventFlow
    override fun release() {
        released = true
        handler.removeCallbacks(settleTick)
        handler.removeCallbacks(healthTick)
        settling = false
        settlingState.value = false
        playWhenAttached = false
        viewsAttached = false
        handler.removeCallbacks(lookCheck)
        mediaPlayer.stop()
        mediaPlayer.detachViews()
        mediaPlayer.release()
        libVlc.release()
        // Older builds wrote the Cablegram subtitles to files for VLC; clear any left behind.
        runCatching { appContext.cacheDir.listFiles { f -> f.name.startsWith("cablegram-subtitle-") }?.forEach { it.delete() } }
    }

    /** Once a second while the film really plays; paused, held or seeking starts a new window. */
    private fun healthStep() {
        if (released) return
        if (!mediaPlayer.isPlaying) { decodeHealth.pause(); return }
        val stats = runCatching { mediaPlayer.media?.stats }.getOrNull()
        if (settling || stats == null) {
            decodeHealth.pause()
        } else if (decodeHealth.sample(SystemClock.elapsedRealtime(), stats.displayedPictures, stats.lostPictures)) {
            strugglingState.value = decodeHealth.struggling
        }
        handler.postDelayed(healthTick, HEALTH_SAMPLE_MS)
    }

    private fun ensureViewsAttached() {
        if (viewsAttached || !videoLayout.isAttachedToWindow) return
        if (videoLayout.width <= 0 || videoLayout.height <= 0) {
            videoLayout.post { ensureViewsAttached() }
            return
        }
        // TextureView (last arg true) is required inside Compose: SurfaceView is a separate
        // window and often leaves the first decoded frame stuck while audio keeps running.
        val texture = debugProp("debug.cablegram.sv") != "1"
        android.util.Log.i("CGEXP", "attachViews textureView=$texture dav1d=${debugProp("debug.cablegram.dav1d")}")
        mediaPlayer.attachViews(videoLayout, null, true, texture)
        viewsAttached = true
        applyAspectRatio()
        if (playWhenAttached) {
            playWhenAttached = false
            mediaPlayer.play()
        }
    }

    private fun attachMedia(url: String, startPositionMs: Long, headers: Map<String, String>) {
        val media = Media(libVlc, Uri.parse(url)).apply {
            setHWDecoderEnabled(true, false)
            // AV1 through MediaCodec into our TextureView stays black on some TVs (Chromecast with Google TV) while
            // audio plays. Prefer the dav1d software decoder for AV1; it declines every other codec, which then gets
            // the hardware decoder as before. A later :codec= replaces the one setHWDecoderEnabled set.
            if (debugProp("debug.cablegram.dav1d") == "1") addOption(":codec=dav1d,mediacodec_ndk,mediacodec_jni,all")
            addOption(":network-caching=1500")
            addOption(":http-user-agent=Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Cablegram/1.0")
            headers.entries
                .filter { (name, value) -> name.matches(Regex("[A-Za-z0-9-]+")) && !value.contains('\n') && !value.contains('\r') }
                .forEach { (name, value) ->
                    when (name.lowercase()) {
                        "referer" -> addOption(":http-referrer=$value")
                        "user-agent" -> addOption(":http-user-agent=$value")
                        else -> addOption(":http-header=$name: $value")
                    }
                }
            addOption(":http-reconnect")
            if (startPositionMs > 0) addOption(":start-time=${startPositionMs / 1000.0}")
        }
        mediaPlayer.media = media
        media.release()
        restorePlaybackSettings()
    }

    private fun flushPendingSeek(): Boolean {
        val target = pendingSeekMs ?: return true
        if (!mediaPlayer.isSeekable) return false
        val length = mediaPlayer.length
        pendingSeekMs = null
        playedClock.onSeek(target, SystemClock.elapsedRealtime())
        if (length > 0L) {
            mediaPlayer.position = (target.toFloat() / length.toFloat()).coerceIn(0f, 1f)
        } else {
            mediaPlayer.time = target
        }
        if (resumeAfterSeek && !mediaPlayer.isPlaying) mediaPlayer.play()
        // Only a seek during playback: the first, start-up seek is not followed by a hold.
        if (startedOnce) beginSettle(resumePlaying = resumeAfterSeek)
        resumeAfterSeek = true
        return true
    }

    /**
     * After a seek the decoder often starts between keyframes: pictures are frozen or gray until the next
     * keyframe, and a decoder that cannot keep up drops frames and breaks the ones after them. So playback is
     * held, and the screen shows a spinner, until the stream has buffered again and, once playing, a full second
     * passes with pictures displayed and none lost or corrupt (or a time limit is reached).
     */
    private fun beginSettle(resumePlaying: Boolean) {
        handler.removeCallbacks(settleTick)
        settling = true
        settleStartedAt = SystemClock.elapsedRealtime()
        settleResume = resumePlaying
        settleResumed = !resumePlaying // a paused player is not resumed, only waited for
        settleBuffered = false
        settleSampleAt = 0L
        settleShownAtStart = runCatching { mediaPlayer.media?.stats?.displayedPictures }.getOrNull() ?: 0
        if (resumePlaying && mediaPlayer.isPlaying) mediaPlayer.pause()
        settlingState.value = true
        handler.postDelayed(settleTick, SETTLE_TICK_MS)
    }

    private fun settleStep() {
        if (!settling) return
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - settleStartedAt
        if (!settleResume) {
            // The viewer had paused: nothing plays, so wait only for the seek's buffering to finish.
            if ((settleBuffered && elapsed >= SETTLE_MIN_HOLD_MS) || elapsed >= SETTLE_MAX_HOLD_MS) { endSettle(); return }
        } else if (!settleResumed) {
            // Holding: play again once buffered (and briefly settled), or when waiting is no use.
            if ((settleBuffered && elapsed >= SETTLE_MIN_HOLD_MS) || elapsed >= SETTLE_MAX_HOLD_MS) {
                settleResumed = true
                mediaPlayer.play()
            }
        } else if (mediaPlayer.isPlaying) {
            val stats = runCatching { mediaPlayer.media?.stats }.getOrNull()
            if (stats != null) {
                if (settleSampleAt == 0L) {
                    settleSampleAt = now; settleSampleTime = mediaPlayer.time; settleLost = stats.lostPictures; settleCorrupt = stats.demuxCorrupted; settleShown = stats.displayedPictures
                } else if (now - settleSampleAt >= SETTLE_SAMPLE_MS) {
                    // "Playing" isn't enough: while a slow source catches up VLC says playing and the position stands still.
                    val clean = stats.lostPictures == settleLost && stats.demuxCorrupted == settleCorrupt &&
                        stats.displayedPictures - settleShown >= SETTLE_MIN_PICTURES && mediaPlayer.time != settleSampleTime
                    if (clean) { endSettle(); return }
                    settleSampleAt = now; settleSampleTime = mediaPlayer.time; settleLost = stats.lostPictures; settleCorrupt = stats.demuxCorrupted; settleShown = stats.displayedPictures
                }
            } else if (elapsed >= SETTLE_MIN_HOLD_MS + SETTLE_SAMPLE_MS) {
                endSettle(); return
            }
        }
        val shown = runCatching { mediaPlayer.media?.stats?.displayedPictures }.getOrNull() ?: 0
        if (settleHoldOver(elapsed, shown - settleShownAtStart)) { endSettle(); return }
        handler.postDelayed(settleTick, SETTLE_TICK_MS)
    }

    private fun endSettle() {
        handler.removeCallbacks(settleTick)
        if (!settling) return
        settling = false
        // Never leave the film paused by the hold itself.
        if (settleResume && !settleResumed) mediaPlayer.play()
        // Ending paused: the hold hid VLC's Paused event, so tell the screen, or its play button would first "pause".
        if (!settleResume && !mediaPlayer.isPlaying) eventFlow.tryEmit(PlayerEvent.IsPlayingChanged(false))
        settlingState.value = false
    }

    @Volatile private var released = false

    private fun refreshTracks() {
        // VLC lists a "Disable" pseudo-track (id -1) in both lists. The subtitle menu has its own "Off", and audio
        // has mute, so the pseudo-tracks are left out.
        availableAudioTracks = mediaPlayer.audioTracks?.filter { it.id >= 0 }?.map { PlayerTrack(it.id, it.name ?: "Audio ${it.id}") } ?: emptyList()
        val tracks = mediaPlayer.spuTracks.orEmpty().filter { it.id >= 0 }
        availableSubtitleTracks = tracks.map { track ->
            PlayerTrack(track.id, track.name?.trim()?.takeIf { it.isNotEmpty() } ?: "Subtitle ${track.id}")
        } + currentSubtitles.mapIndexed { index, subtitle -> PlayerTrack(SMART_TRACK_BASE + index, subtitle.label) }
        availableEmbeddedSubtitles = embeddedSubtitleInfo(tracks.map { it.id to (it.name?.trim()?.takeIf(String::isNotEmpty) ?: "Subtitle ${it.id}") })
        runCatching { android.util.Log.d("SubtitleTracks", "spu tracks: ${mediaPlayer.spuTracks?.map { "${it.id}='${it.name}'" }}") }
        eventFlow.tryEmit(PlayerEvent.TracksChanged)
    }

    @Volatile private var availableEmbeddedSubtitles: List<app.cablegram.data.EmbeddedSubtitleTrack> = emptyList()

    /** Language and codec come from the media's own track list; the player's list has only an id and a name. */
    private fun embeddedSubtitleInfo(tracks: List<Pair<Int, String>>): List<app.cablegram.data.EmbeddedSubtitleTrack> {
        val media = mediaPlayer.media ?: return tracks.map { (id, label) -> app.cablegram.data.EmbeddedSubtitleTrack(id, label, null, true) }
        val info = try {
            (0 until media.trackCount).mapNotNull { media.getTrack(it) }.filter { it.type == IMedia.Track.Type.Text }.associateBy { it.id }
        } catch (_: Throwable) { emptyMap() } finally { media.release() }
        return tracks.map { (id, label) ->
            val track = info[id]
            app.cablegram.data.EmbeddedSubtitleTrack(id, label, track?.language?.takeIf(String::isNotBlank), track == null || !(isPictureSubtitleCodec(track.codec.orEmpty()) || isPictureSubtitleCodec(fourccName(track.fourcc))))
        }
    }

    private fun restorePlaybackSettings() {
        mediaPlayer.rate = playbackRate
        applyAspectRatio()
        mediaPlayer.audioDelay = audioDelayMs * 1_000L
        mediaPlayer.spuDelay = subtitleDelayMs * 1_000L
    }

    private fun applyAspectRatio() {
        when (aspectRatioMode) {
            PlayerAspectRatio.FIT -> {
                mediaPlayer.aspectRatio = null
                mediaPlayer.scale = 0f
            }
            PlayerAspectRatio.FILL -> {
                mediaPlayer.aspectRatio = "${videoLayout.width.coerceAtLeast(1)}:${videoLayout.height.coerceAtLeast(1)}"
                mediaPlayer.scale = 0f
            }
            PlayerAspectRatio.CROP -> {
                mediaPlayer.aspectRatio = null
                mediaPlayer.scale = cropScale()
            }
            PlayerAspectRatio.RATIO_16_9 -> {
                mediaPlayer.aspectRatio = "16:9"
                mediaPlayer.scale = 0f
            }
            PlayerAspectRatio.RATIO_4_3 -> {
                mediaPlayer.aspectRatio = "4:3"
                mediaPlayer.scale = 0f
            }
            PlayerAspectRatio.ZOOM -> {
                mediaPlayer.aspectRatio = null
                mediaPlayer.scale = (cropScale() * 1.25f).coerceAtLeast(1.25f)
            }
        }
    }

    private fun cropScale(): Float {
        val vw = mediaPlayer.currentVideoTrack?.width?.takeIf { it > 0 } ?: videoLayout.width
        val vh = mediaPlayer.currentVideoTrack?.height?.takeIf { it > 0 } ?: videoLayout.height
        val sw = videoLayout.width.takeIf { it > 0 } ?: vw
        val sh = videoLayout.height.takeIf { it > 0 } ?: vh
        if (vw <= 0 || vh <= 0 || sw <= 0 || sh <= 0) return 1f
        val video = vw.toFloat() / vh.toFloat()
        val screen = sw.toFloat() / sh.toFloat()
        return if (screen > video) screen / video else video / screen
    }

    private fun restoreTrackSelections() {
        selectedAudioTrackId?.takeIf { selected -> mediaPlayer.audioTracks?.any { it.id == selected } == true }?.let(mediaPlayer::setAudioTrack)
        requestedSubtitleTrackId?.takeIf { selected -> mediaPlayer.spuTracks?.any { it.id == selected } == true }?.let(mediaPlayer::setSpuTrack)
        // VLC may turn on a default embedded track by itself; it stays off while the app draws a Cablegram subtitle.
        if (overlayIndex != null) mediaPlayer.setSpuTrack(-1)
    }

    @Composable override fun VideoSurface(modifier: Modifier, showController: Boolean) {
        // The view stays while the film reopens for a new subtitle look on another VLC player; it is attached to the
        // one playing now.
        DisposableEffect(Unit) {
            onDispose {
                playWhenAttached = false
                if (viewsAttached) {
                    viewsAttached = false
                    mediaPlayer.detachViews()
                }
            }
        }
        AndroidView(
            factory = {
                videoLayout.layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                )
                videoLayout
            },
            update = { ensureViewsAttached() },
            modifier = modifier,
        )
    }
}

/** Long enough for the video's own tracks to be listed first, so the Cablegram track is the only new one. */
/** Cablegram subtitles' track ids start here, far above the ids VLC gives its own tracks. */
internal const val SMART_TRACK_BASE = 100_000

/**
 * The play/pause state a viewer's seek keeps. During the hold after a seek the player is paused on purpose, so it
 * counts as playing when the hold is going to resume it: a second seek during the hold (two presses of +10 s) must not
 * leave the video paused.
 */
internal fun resumeAfterUserSeek(settling: Boolean, settleResume: Boolean, playing: Boolean): Boolean =
    if (settling) settleResume else playing

private fun debugProp(key: String): String =
    runCatching { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, key) as String }.getOrDefault("")

/** The hold ends once pictures are moving (dirty or not), or after [SETTLE_GIVE_UP_MS], when the stall timers take over. */
internal fun settleHoldOver(elapsedMs: Long, picturesSinceSeek: Int): Boolean =
    elapsedMs >= SETTLE_GIVE_UP_MS || (elapsedMs >= SETTLE_MAX_TOTAL_MS && picturesSinceSeek >= SETTLE_MIN_PICTURES)

/** VLC codec names (fourcc) of subtitles that are pictures: their look is fixed in the file, only their timing changes. */
/** VLC reports a newly picked track a moment after it is set. */
private const val LOOK_CHECK_DELAY_MS = 500L

internal fun isPictureSubtitleCodec(codec: String): Boolean = codec.trim().lowercase() in PICTURE_SUBTITLE_CODECS

/** Bitmap subtitle formats, by common name and by VLC's fourcc (PGS is "bdpg", SCTE-27 "sc27"). */
private val PICTURE_SUBTITLE_CODECS = setOf(
    "pgs", "bdpg", "hdmv_pgs_subtitle", "spu", "dvd_subtitle", "dvbs", "dvb_subtitle", "xsub",
    "cvd", "ogt", "telx", "scte27", "sc27",
)

/** VLC's numeric fourcc as its four letters (VLC_FOURCC packs the first letter in the lowest byte). */
internal fun fourccName(fourcc: Int): String = String(CharArray(4) { ((fourcc shr (8 * it)) and 0xFF).toChar() })
