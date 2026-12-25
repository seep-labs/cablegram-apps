package app.cablegram.ui

import androidx.compose.foundation.layout.aspectRatio
import android.app.Activity
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Text
import app.cablegram.player.SubtitleStyle
import app.cablegram.MainActivity
import app.cablegram.R
import app.cablegram.data.PlaybackResponse
import app.cablegram.data.STREAM_LINK_PARAM
import app.cablegram.data.playbackNeedsReload
import app.cablegram.data.TvCommand
import app.cablegram.data.validationError
import app.cablegram.player.CableGramPlayer
import app.cablegram.player.ControlsFocus
import app.cablegram.player.DpadKey
import app.cablegram.player.HudEffect
import app.cablegram.player.HudTrack
import app.cablegram.player.MenuSection
import app.cablegram.player.PlaybackHud
import app.cablegram.player.PlaybackHudContext
import app.cablegram.player.PlaybackHudState
import app.cablegram.player.PlaybackPreferencesStore
import app.cablegram.player.OverlayMenu
import app.cablegram.player.PlayerSettings
import app.cablegram.player.PlayerSettingsPreference
import app.cablegram.player.SettingsRow
import app.cablegram.player.SubtitlePreference
import app.cablegram.player.matchSubtitleTrack
import app.cablegram.player.PlayerEvent
import app.cablegram.player.PlayerSource
import app.cablegram.data.smartSubtitles
import app.cablegram.player.VlcCableGramPlayer
import app.cablegram.player.menuOptions
import app.cablegram.player.reducePlaybackHud
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

@Composable
fun PlayerScreen(
    videoId: String,
    title: String,
    playback: PlaybackResponse,
    isLive: Boolean = false,
    durationSeconds: Int? = null,
    /** Stays on screen while a slow source opens, so the wait isn't a black screen. */
    waitingScreen: (@Composable () -> Unit)? = null,
    onState: (Int, Int?, Boolean, Int, Boolean, String) -> Unit,
    remoteCommand: TvCommand?,
    remoteTitleCommandId: String?,
    onRemoteCommandConsumed: (String, String?) -> Unit,
    onRemotePlaybackResult: (String?) -> Unit,
    onPlayerEvent: (PlayerEvent, Long, Long?) -> Unit,
    onRenewPlayback: suspend () -> PlaybackResponse?,
    subtitleRefreshVersion: Int = 0,
    onReloadSubtitles: suspend () -> app.cablegram.data.SubtitlePlaybackResponse? = { null },
    /** The subtitle on screen and the ones to switch to, for the phone's Subtitles screen. */
    onSubtitleReport: (app.cablegram.data.ReportedSubtitle?, List<app.cablegram.data.ReportedSubtitle>?) -> Unit = { _, _ -> },
    onBack: () -> Unit,
    errorVideoUrl: String? = null,
    /** The profile's subtitle look (#241): Cablegram subtitles are drawn in it, and Player Settings changes it. */
    subtitleStyle: SubtitleStyle = SubtitleStyle.DEFAULT,
    onSubtitleStyleChange: (SubtitleStyle) -> Unit = {},
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val context = LocalContext.current
    val activity = androidx.activity.compose.LocalActivity.current as? MainActivity
    val player = remember(playback.url) { VlcCableGramPlayer(context) }
    var error by remember(playback.url) { mutableStateOf<String?>(null) }
    var lastVolume by remember { mutableFloatStateOf(1f) }
    var volumeFeedback by remember { mutableStateOf<VolumeFeedback?>(null) }
    var volumeFeedbackVersion by remember { mutableIntStateOf(0) }
    var isPlaying by remember(playback.url) { mutableStateOf(false) }
    var hasStarted by remember(playback.url) { mutableStateOf(false) }
    // After a seek the player holds playback until pictures are clean; the screen shows a spinner meanwhile.
    var settling by remember(playback.url) { mutableStateOf(false) }
    var struggling by remember(playback.url) { mutableStateOf(false) }
    // Spec 003: a short notice when the stream moves between LAN and relay (or waits on the phone).
    var transportNotice by remember(playback.url) { mutableStateOf<String?>(null) }
    var switchingSource by remember(playback.url) { mutableStateOf(false) }
    // Shown with the Cablegram loop from the moment a path is lost until the new one plays.
    var transition by remember(playback.url) { mutableStateOf<SourceTransition?>(null) }
    var lastSourceError by remember(playback.url) { mutableStateOf<String?>(null) }
    // CAB-15: the source is opened (it passed its probe) and nothing has played yet; bounds the silent start.
    var loaded by remember(playback.url) { mutableStateOf(false) }
    // The film's tracks are known, so its decoder is about to start: the waiting clip stops first, because a small TV
    // may not manage two hardware decoders.
    var streamOpened by remember(playback.url) { mutableStateOf(false) }
    var startupSwitched by remember(playback.url) { mutableStateOf(false) }
    // #252: the path that was playing has been re-opened once since playback last moved.
    var currentReopened by remember(playback.url) { mutableStateOf(false) }
    // Seconds played since then: the couple still buffered do not count as recovered.
    var playedSinceReopen by remember(playback.url) { mutableStateOf(0) }
    // The other path or a re-open was tried at least once, for the failure report (#252).
    var recoveryTried by remember(playback.url) { mutableStateOf(false) }
    // Retry reopens the title; it resumes where playback last moved, not at a seek target that never played.
    var retryCount by remember(playback.url) { mutableIntStateOf(0) }
    var reachedMs by remember(playback.url) { mutableLongStateOf(0L) }
    var recoveryChoice by remember(playback.url) { mutableStateOf(RecoveryChoice.RETRY) }
    LaunchedEffect(remoteTitleCommandId, hasStarted, isPlaying, error) {
        if (error != null) onRemotePlaybackResult("playback_failed")
        else if (hasStarted && isPlaying) onRemotePlaybackResult(null)
    }
    var streamHealth by remember(playback.url) { mutableStateOf(StreamHealth.GOOD) }
    val fallbackDurationMs = (durationSeconds ?: 0) * 1000L
    var currentPositionMs by remember(playback.url) { mutableLongStateOf(0L) }
    var currentDurationMs by remember(playback.url) { mutableLongStateOf(fallbackDurationMs) }
    var trackGeneration by remember(playback.url) { mutableIntStateOf(0) }
    var hud by remember(playback.url) { mutableStateOf(PlaybackHudState()) }
    var userInteractionCount by remember { mutableIntStateOf(0) }
    var selectedAudioId by remember(playback.url) { mutableStateOf<String?>(null) }
    var selectedSubtitleId by remember(playback.url) { mutableStateOf<String?>(null) }
    var subtitleChoiceApplied by remember(videoId) { mutableStateOf(false) }
    var forceSmartSubtitle by remember(videoId) { mutableStateOf(false) }
    var seenSubtitleRefresh by remember(videoId) { mutableIntStateOf(subtitleRefreshVersion) }
    val playbackPrefs = remember { PlaybackPreferencesStore(context) }
    var playerSettings by remember { mutableStateOf(playbackPrefs.playerSettings()) }
    var activePlayback by remember(playback.url) { mutableStateOf(playback) }
    val playbackHttp = remember { app.cablegram.data.cablegramHttpClient().build() }
    // A position in the last 5% (credits / an unrecorded finish) starts over instead of ending instantly.
    val resume = (playback.resumePositionSeconds ?: 0)
        .takeUnless { pos -> durationSeconds != null && durationSeconds > 0 && pos >= durationSeconds * 95 / 100 }
        ?.times(1000L) ?: 0L
    // A title started from the phone resumes directly: nobody may be holding
    // the TV remote to answer the Resume / Start over prompt.
    var start by remember(playback.url) {
        mutableStateOf<Long?>(if (resume <= 0) 0L else if (remoteTitleCommandId != null) resume else null)
    }
    val focus = remember { FocusRequester() }
    val currentSubtitleStyle by androidx.compose.runtime.rememberUpdatedState(subtitleStyle)
    // Subtitles VLC draws from the file take a new look by reopening the film in place; a run of changes from the
    // phone or the settings menu is one reopen, a moment after the last.
    LaunchedEffect(player, subtitleStyle) {
        delay(SUBTITLE_LOOK_SETTLE_MS)
        player.applySubtitleLook()
    }
    /** The live shift the phone sends while lining subtitles up (`subtitle_delay`), added to the viewer's own delay. */
    var phoneSubtitleShiftMs by remember { mutableStateOf(0L) }
    /** Saved timing fixes for the tracks inside the file, by [app.cablegram.data.EmbeddedSubtitleKeys] key. */
    var embeddedTimings by remember(videoId) { mutableStateOf<Map<String, Long>>(emptyMap()) }

    /** Re-open the title on the other path (LAN ↔ relay) at the current position. */
    suspend fun switchSource(resumeAtMs: Long? = null): Boolean {
        if (switchingSource) return false
        val next = activePlayback.fallbackUrl
            ?: activePlayback.fallbackResolver?.invoke()?.also { activePlayback = activePlayback.copy(fallbackUrl = it, fallbackResolver = null) }
            ?: return false
        switchingSource = true
        transition = transitionTo(next, resources = ui)
        try {
            val current = activePlayback.url
            val failure = reachableSource(playbackHttp, next, activePlayback.fallbackHeaders, quick = !isRelayUrl(next)) { transportNotice = it }
            if (failure != null) {
                lastSourceError = failure
                transition = null
                return false
            }
            val resumeAt = ((resumeAtMs ?: player.positionMs) - 2_000).coerceAtLeast(0)
            // The two paths swap places, each with its own headers: a cloud token never goes to the other path.
            activePlayback = activePlayback.copy(
                url = next, headers = activePlayback.fallbackHeaders, fallbackUrl = current, fallbackHeaders = activePlayback.headers,
            )
            player.load(PlayerSource(next, resumeAt, activePlayback.mimeType, activePlayback.headers, activePlayback.smartSubtitles()))
            transportNotice = transportNoticeFor(next)
            Log.i(PLAYBACK_LOG_TAG, "Switched source to ${if (isRelayUrl(next)) "relay" else "LAN"} at ${resumeAt / 1000}s")
            return true
        } finally {
            switchingSource = false
        }
    }

    /**
     * #252: the other path failed after a stall or a lost stream, but the path that was playing may be back (a phone
     * returning from the background). Re-open it at [resumeAtMs], once until playback moves again, before the viewer
     * gets the Retry panel.
     */
    suspend fun reopenCurrent(resumeAtMs: Long): Boolean {
        if (switchingSource || currentReopened) return false
        val current = activePlayback.url ?: return false
        currentReopened = true
        playedSinceReopen = 0
        switchingSource = true
        try {
            if (isTelegramLocalUrl(current)) {
                // No probe: it reads the start of the file, which would pull Telegram's download window back there.
                transition = transitionTo(current, resources = ui)
            } else {
                val (code, _) = probeSource(playbackHttp, current, activePlayback.headers, REOPEN_PROBE_MS)
                if (code == null || code !in 200..299) return false
            }
            val resumeAt = (resumeAtMs - 2_000).coerceAtLeast(0)
            player.load(PlayerSource(current, resumeAt, activePlayback.mimeType, activePlayback.headers, activePlayback.smartSubtitles()))
            lastSourceError = null
            transition = null
            Log.i(PLAYBACK_LOG_TAG, "Re-opened the current source at ${resumeAt / 1000}s")
            return true
        } finally {
            switchingSource = false
        }
    }

    /**
     * The other path, or else the same one again (#252). This TV's own Telegram goes first instead: the phone may be
     * away, and going through it uses its data and the relay allowance.
     */
    suspend fun recoverSource(resumeAtMs: Long? = null): Boolean {
        val at = resumeAtMs ?: player.positionMs
        recoveryTried = true
        if (activePlayback.url?.let(::isTelegramLocalUrl) == true) return reopenCurrent(at) || switchSource(at)
        return switchSource(at) || reopenCurrent(at)
    }

    fun exit() {
        // After a failure the player may sit on a seek target that never played; report where it really got to.
        val exitMs = if (error != null) reachedMs else player.positionMs
        if (exitMs > 0) {
            val p = (exitMs / 1000).toInt()
            val totalD = currentDurationMs.takeIf { it > 0 }?.div(1000)?.toInt()
            // R-3: final state on exit so stop/completed is persisted, not just positions.
            onState(p, totalD, false, (player.volume * 100).toInt(), player.volume == 0f, "libvlc")
        }
        onBack()
    }

    fun hudContext(): PlaybackHudContext {
        val audio = player.audioTracks.map { HudTrack(it.id.toString(), it.label) }
        val subs = player.subtitleTracks.map { HudTrack(it.id.toString(), it.label) }
        return PlaybackHudContext(
            isPlaying = player.isPlaying,
            positionMs = if (hud.seekFlashDeltaMs != null) currentPositionMs else player.positionMs,
            durationMs = (player.durationMs ?: currentDurationMs).coerceAtLeast(0L),
            audioTracks = audio,
            subtitleTracks = subs,
            // Until someone chooses, the track VLC picked by default is the selected one.
            selectedAudioId = selectedAudioId ?: player.activeAudioTrackId,
            selectedSubtitleId = selectedSubtitleId,
            playbackSpeed = playerSettings.playbackSpeed,
            aspectRatio = playerSettings.aspectRatio,
            audioDelayMs = playerSettings.audioDelayMs,
            subtitleDelayMs = playerSettings.subtitleDelayMs,
        )
    }

    /** The timing-fix key of [trackId] when it is a track inside the file. */
    fun embeddedKeyOf(trackId: String?): String? {
        val id = trackId?.toIntOrNull() ?: return null
        val tracks = player.embeddedSubtitles
        val index = tracks.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return null
        return app.cablegram.data.EmbeddedSubtitleKeys.keys(tracks.map { it.language })[index]
    }
    fun embeddedBaseMs(): Long = embeddedKeyOf(selectedSubtitleId)?.let(embeddedTimings::get) ?: 0L
    /** The viewer's own delay, the saved fix of a track inside the file, and the phone's live shift. */
    fun applySubtitleDelay() = player.setSubtitleDelayMs(playerSettings.subtitleDelayMs + embeddedBaseMs() + phoneSubtitleShiftMs)
    /** Takes the saved fixes; the phone's live shift was relative to the old one, so it ends when the current one changes. */
    fun takeEmbeddedTimings(response: app.cablegram.data.SubtitlePlaybackResponse) {
        val next = response.embeddedTimings.associate { it.track to it.offsetMs }
        if (next == embeddedTimings) return
        val before = embeddedBaseMs()
        embeddedTimings = next
        if (embeddedBaseMs() != before) phoneSubtitleShiftMs = 0L
        applySubtitleDelay()
    }

    fun applySavedSubtitleIfNeeded() {
        if (subtitleChoiceApplied) return
        val saved = playbackPrefs.subtitle(videoId)
        // A Cablegram subtitle the person just added or changed is the one to show, even over an older "Off" or
        // another track remembered for this video. Once they choose again for that subtitle, that choice is kept.
        val smart = activePlayback.smartSubtitles().firstOrNull()
        if (smart != null && (forceSmartSubtitle || saved?.smartId != smart.id)) {
            val track = player.subtitleTracks.lastOrNull { it.label == smart.label } ?: return  // not listed yet: try on the next update
            selectedSubtitleId = track.id.toString()
            player.selectSubtitle(selectedSubtitleId)
            playbackPrefs.saveSubtitle(videoId, SubtitlePreference(off = false, trackId = selectedSubtitleId, label = smart.label, smartId = smart.id))
            forceSmartSubtitle = false
            subtitleChoiceApplied = true
            return
        }
        if (saved == null) {
            // VLC may automatically enable a default/forced embedded track. Reflect the
            // actual player selection so the subtitle menu does not incorrectly show Off.
            selectedSubtitleId = player.activeSubtitleTrackId
            return
        }
        if (saved.off) {
            selectedSubtitleId = null
            player.selectSubtitle(null)
            subtitleChoiceApplied = true
            return
        }
        if (player.subtitleTracks.isEmpty()) return
        val matched = matchSubtitleTrack(saved, player.subtitleTracks)
        if (matched != null) {
            selectedSubtitleId = matched
            player.selectSubtitle(matched)
        }
        subtitleChoiceApplied = true
    }

    suspend fun reloadSubtitles() {
        val response = onReloadSubtitles() ?: return
        takeEmbeddedTimings(response)
        val fetched = response.subtitles
        val prevSmart = activePlayback.smartSubtitles()
        val nextPlayback = activePlayback.copy(subtitles = fetched)
        val nextSmart = nextPlayback.smartSubtitles()
        if (nextSmart == prevSmart) return
        activePlayback = nextPlayback
        phoneSubtitleShiftMs = 0L
        applySubtitleDelay()
        player.updateSmartSubtitles(nextSmart)
        if (nextSmart.isNotEmpty()) {
            forceSmartSubtitle = true
            subtitleChoiceApplied = false
        } else {
            val activeLabel = player.subtitleTracks.firstOrNull { it.id.toString() == selectedSubtitleId }?.label
            if (activeLabel != null && prevSmart.any { it.label == activeLabel }) {
                selectedSubtitleId = null
                player.selectSubtitle(null)
            }
        }
    }

    // The saved fixes for tracks inside the file, applied once the track list says which track is on.
    LaunchedEffect(videoId) { onReloadSubtitles()?.let(::takeEmbeddedTimings) }

    // The phone's Subtitles screen follows what is on screen here.
    LaunchedEffect(selectedSubtitleId, trackGeneration, embeddedTimings, phoneSubtitleShiftMs, activePlayback) {
        val embedded = player.embeddedSubtitles
        val keys = app.cablegram.data.EmbeddedSubtitleKeys.keys(embedded.map { it.language })
        val tracks = embedded.mapIndexed { i, t ->
            app.cablegram.data.ReportedSubtitle("embedded", t.id.toString(), keys[i], app.cablegram.data.EmbeddedSubtitleKeys.language(t.language).takeIf { it != "und" }, t.label, t.text)
        } + player.subtitleTracks.filter { t -> embedded.none { it.id == t.id } }.map { t ->
            app.cablegram.data.ReportedSubtitle("cablegram", t.id.toString(), label = t.label, text = true)
        }
        val current = selectedSubtitleId?.let { id -> tracks.firstOrNull { it.id == id } }?.copy(delayMs = embeddedBaseMs() + phoneSubtitleShiftMs)
            ?: app.cablegram.data.ReportedSubtitle("off")
        onSubtitleReport(current, tracks)
    }

    LaunchedEffect(subtitleRefreshVersion) {
        if (subtitleRefreshVersion != seenSubtitleRefresh) {
            seenSubtitleRefresh = subtitleRefreshVersion
            reloadSubtitles()
        }
    }

    fun applyEffects(effects: List<HudEffect>) {
        effects.forEach { effect ->
            when (effect) {
                HudEffect.ExitPlayer -> exit()
                HudEffect.Play -> player.play()
                HudEffect.Pause -> player.pause()
                is HudEffect.SeekBy -> {
                    val next = (player.positionMs + effect.deltaMs).coerceAtLeast(0L)
                    player.seekTo(next)
                    currentPositionMs = next
                }
                is HudEffect.SeekTo -> {
                    player.seekTo(effect.positionMs)
                    currentPositionMs = effect.positionMs
                }
                is HudEffect.SelectAudio -> {
                    selectedAudioId = effect.trackId
                    player.selectAudio(effect.trackId)
                }
                is HudEffect.SelectSubtitle -> {
                    if (effect.trackId != selectedSubtitleId) phoneSubtitleShiftMs = 0L
                    selectedSubtitleId = effect.trackId
                    player.selectSubtitle(effect.trackId)
                    applySubtitleDelay()
                    subtitleChoiceApplied = true
                    val label = player.subtitleTracks.firstOrNull { it.id.toString() == effect.trackId }?.label
                    playbackPrefs.saveSubtitle(
                        videoId,
                        SubtitlePreference(off = effect.trackId == null, trackId = effect.trackId, label = label, smartId = activePlayback.smartSubtitles().firstOrNull()?.id),
                    )
                }
                is HudEffect.SetPlaybackSpeed -> {
                    playerSettings = playerSettings.copy(playbackSpeed = effect.rate).also {
                        player.setPlaybackSpeed(it.playbackSpeed)
                        playbackPrefs.savePlayerSettings(it)
                    }
                }
                is HudEffect.SetAspectRatio -> {
                    playerSettings = playerSettings.copy(aspectRatio = effect.mode).also {
                        player.setAspectRatio(it.aspectRatio)
                        playbackPrefs.savePlayerSettings(it)
                    }
                }
                is HudEffect.SetAudioDelay -> {
                    playerSettings = playerSettings.copy(audioDelayMs = effect.delayMs).also {
                        player.setAudioDelayMs(it.audioDelayMs)
                        playbackPrefs.savePlayerSettings(it)
                    }
                }
                is HudEffect.SetSubtitleDelay -> {
                    playerSettings = playerSettings.copy(subtitleDelayMs = effect.delayMs).also(playbackPrefs::savePlayerSettings)
                    applySubtitleDelay()
                }
                is HudEffect.StepSubtitleStyle -> onSubtitleStyleChange(currentSubtitleStyle.step(effect.field, effect.delta))
            }
        }
    }

    fun mapDpad(keyCode: Int): DpadKey? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> DpadKey.UP
        KeyEvent.KEYCODE_DPAD_DOWN -> DpadKey.DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> DpadKey.LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> DpadKey.RIGHT
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> DpadKey.OK
        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> DpadKey.BACK
        else -> null
    }

    fun key(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    player.play()
                    hud = hud.copy(controlsVisible = true, overlay = OverlayMenu.CLOSED)
                    userInteractionCount++
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    player.pause()
                    hud = hud.copy(controlsVisible = true, overlay = OverlayMenu.CLOSED)
                    userInteractionCount++
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (player.isPlaying) player.pause() else player.play()
                    hud = hud.copy(controlsVisible = true, overlay = OverlayMenu.CLOSED)
                    userInteractionCount++
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    player.seekTo(player.positionMs + PlaybackHud.SEEK_STEP_MS)
                    currentPositionMs = player.positionMs + PlaybackHud.SEEK_STEP_MS
                    hud = hud.copy(seekFlashDeltaMs = PlaybackHud.SEEK_STEP_MS, controlsVisible = false)
                    userInteractionCount++
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val target = PlaybackHud.seekTargetMs(player.positionMs, -PlaybackHud.SEEK_STEP_MS)
                    player.seekTo(target)
                    currentPositionMs = target
                    hud = hud.copy(seekFlashDeltaMs = -PlaybackHud.SEEK_STEP_MS, controlsVisible = false)
                    userInteractionCount++
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                if (event.action == KeyEvent.ACTION_DOWN) exit()
                return true
            }
        }
        val dpad = mapDpad(event.keyCode) ?: return false
        if (event.action != KeyEvent.ACTION_DOWN) return true
        if (error != null) {
            // The failure panel owns the remote: Retry or Back, nothing else.
            when (dpad) {
                DpadKey.LEFT, DpadKey.RIGHT, DpadKey.UP, DpadKey.DOWN -> recoveryChoice = recoveryChoice.toggled()
                DpadKey.OK -> if (recoveryChoice == RecoveryChoice.RETRY) {
                    val from = reachedMs
                    error = null; lastSourceError = null
                    hasStarted = false; isPlaying = false; settling = false; loaded = false; streamOpened = false; startupSwitched = false; currentReopened = false
                    currentPositionMs = from
                    retryCount++
                } else exit()
                DpadKey.BACK -> exit()
            }
            return true
        }
        userInteractionCount++
        val (next, effects) = reducePlaybackHud(hud, dpad, event.repeatCount, hudContext())
        hud = next
        applyEffects(effects)
        return true
    }

    // Targeting Android 16, Back is a predictive-back gesture and the remote's Back key no longer reaches
    // dispatchKeyEvent, so run it through the same layered handling (close panel, hide controls, then exit).
    BackHandler { key(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)) }
    DisposableEffect(activity, start) {
        if (start != null) activity?.setPlayerKeyHandler(::key)
        onDispose { activity?.setPlayerKeyHandler(null) }
    }
    DisposableEffect(player) {
        onDispose {
            val leftAtMs = if (error != null) reachedMs else player.positionMs
            if (leftAtMs > 0) {
                val p = (leftAtMs / 1000).toInt()
                val totalD = currentDurationMs.takeIf { it > 0 }?.div(1000)?.toInt()
                onState(p, totalD, false, 0, true, "libvlc")
            }
            player.release()
        }
    }
    HoldPlaybackSession(player = player, sessionActive = start != null) {
        if (player.positionMs > 0) {
            val totalD = currentDurationMs.takeIf { it > 0 }?.div(1000)?.toInt()
            onState((player.positionMs / 1000).toInt(), totalD, false, (player.volume * 100).toInt(), player.volume == 0f, "libvlc")
        }
        isPlaying = false
        hud = hud.copy(controlsVisible = true, focus = ControlsFocus.PLAY_PAUSE, overlay = OverlayMenu.CLOSED)
    }
    LaunchedEffect(hud.seekFlashDeltaMs, userInteractionCount) {
        if (hud.seekFlashDeltaMs != null && !hud.controlsVisible) {
            delay(PlaybackHud.SEEK_FLASH_MS)
            hud = hud.copy(seekFlashDeltaMs = null)
        }
    }
    LaunchedEffect(hud.controlsVisible, hud.menuOpen, hud.focus, isPlaying, userInteractionCount) {
        if (hud.controlsVisible && isPlaying && !hud.menuOpen && hud.focus != ControlsFocus.TIMELINE) {
            delay(PlaybackHud.AUTO_HIDE_MS)
            hud = hud.copy(controlsVisible = false, previewPositionMs = null, skimmed = false, holdMultiplier = 1)
        }
    }
    // The timeline never holds the screen: skimmed steps land after a short quiet spell, and an idle timeline lets go.
    LaunchedEffect(hud.timelineActive, hud.previewPositionMs, userInteractionCount) {
        if (!hud.timelineActive) return@LaunchedEffect
        val preview = hud.previewPositionMs
        val skimming = preview != null && preview != currentPositionMs
        delay(if (skimming) PlaybackHud.SCRUB_COMMIT_MS else PlaybackHud.AUTO_HIDE_MS)
        if (preview != null && skimming) {
            player.seekTo(preview)
            currentPositionMs = preview
        }
        hud = hud.copy(focus = ControlsFocus.PLAY_PAUSE, previewPositionMs = null, skimmed = false, holdMultiplier = 1)
    }
    LaunchedEffect(player) { player.isSettling.collect { settling = it } }
    LaunchedEffect(player) { player.isStruggling.collect { struggling = it } }
    LaunchedEffect(player, start, retryCount) {
        val position = (if (retryCount > 0) reachedMs else start) ?: return@LaunchedEffect
        if (retryCount == 0) reachedMs = position // a failure before anything played still resumes from here
        if (!isLive) {
            // LAN first with a short probe when a relay path exists; otherwise the full preflight.
            val primary = checkNotNull(activePlayback.url)
            val hasFallback = activePlayback.fallbackUrl != null || activePlayback.fallbackResolver != null
            val primaryError = reachableSource(playbackHttp, primary, activePlayback.headers, quick = hasFallback) { transportNotice = it }
            if (primaryError != null) {
                val fallback = activePlayback.fallbackUrl ?: activePlayback.fallbackResolver?.invoke()
                if (fallback != null) transition = transitionTo(fallback, atStart = true, resources = ui)
                val fallbackError = fallback?.let {
                    reachableSource(playbackHttp, it, activePlayback.fallbackHeaders, quick = false) { notice -> transportNotice = notice }
                }
                if (fallback == null || fallbackError != null) {
                    transition = null
                    error = fallbackError ?: primaryError
                    return@LaunchedEffect
                }
                // Swap headers with the URLs, as switchSource does: a cloud token never goes to the other path.
                activePlayback = activePlayback.copy(
                    url = fallback, headers = activePlayback.fallbackHeaders, fallbackUrl = primary, fallbackHeaders = activePlayback.headers,
                    fallbackResolver = null,
                )
                transportNotice = transportNoticeFor(fallback)
            }
        }
        val url = checkNotNull(activePlayback.url)
        player.load(PlayerSource(url, position, activePlayback.mimeType, activePlayback.headers, activePlayback.smartSubtitles()))
        loaded = true
        player.setPlaybackSpeed(playerSettings.playbackSpeed)
        player.setAspectRatio(playerSettings.aspectRatio)
        player.setAudioDelayMs(playerSettings.audioDelayMs)
        applySubtitleDelay()
        player.events().collect { event ->
            // End/fatal can mean a recoverable source switch; publish them only when terminal below.
            if (event !is PlayerEvent.Fatal && event != PlayerEvent.Ended)
                onPlayerEvent(event, player.positionMs, player.durationMs)
            when (event) {
                is PlayerEvent.IsPlayingChanged -> {
                    isPlaying = event.isPlaying
                    if (event.isPlaying) {
                        hasStarted = true
                        transition = null
                    }
                    applySavedSubtitleIfNeeded()
                }
                is PlayerEvent.Buffering -> {
                    streamHealth = when {
                        event.percent >= 100f -> StreamHealth.GOOD
                        event.percent >= 50f -> StreamHealth.OK
                        else -> StreamHealth.BAD
                    }
                }
                PlayerEvent.TracksChanged -> {
                    streamOpened = true
                    applySavedSubtitleIfNeeded()
                    selectedSubtitleId = player.activeSubtitleTrackId
                    applySubtitleDelay()
                    trackGeneration++
                }
                is PlayerEvent.Fatal -> if (!recoverSource()) {
                    error = failureMessage(activePlayback.url, lastSourceError, event.message)
                    onPlayerEvent(event, player.positionMs, player.durationMs)
                }
                PlayerEvent.Ended -> {
                    // A dropped connection also ends in EOF once VLC's read-ahead buffer drains (it
                    // does not stall). An "end" well before the duration is a lost stream: continue
                    // on the other path instead of recording the title as watched.
                    // CAB-56: VLC's clock lags the last seconds of a file, so ask how far playback really got.
                    val lastPositionMs = maxOf(player.playedThroughMs, currentPositionMs)
                    val durationMs = currentDurationMs
                    if (!isLive && durationMs > 0 && lastPositionMs < durationMs - PREMATURE_END_MARGIN_MS) {
                        Log.w(PLAYBACK_LOG_TAG, "Stream ended early at ${lastPositionMs / 1000}s of ${durationMs / 1000}s")
                        if (!recoverSource(resumeAtMs = lastPositionMs)) {
                            error = failureMessage(activePlayback.url, lastSourceError, lostSourceMessage(activePlayback.url))
                        }
                        return@collect
                    }
                    // Record the title as finished and leave the player; before this the TV sat on a
                    // paused last frame, progress stayed "playing", and the title offered Resume.
                    val totalD = currentDurationMs.takeIf { it > 0 }?.div(1000)?.toInt()
                    if (!isLive && totalD != null) {
                        onState(totalD, totalD, false, (player.volume * 100).toInt(), player.volume == 0f, "libvlc")
                    }
                    onPlayerEvent(PlayerEvent.Ended, player.positionMs, player.durationMs)
                    onBack()
                }
                else -> Unit
            }
        }
    }
    // Spec 003: a stream that stops advancing while "playing" (Wi‑Fi gone, phone asleep) is re-opened
    // on the other path at the current position. CAB-15: this also covers a seek that never recovers (the hold
    // ends on a frozen picture); no fallback or a failed one ends in the Retry / Back panel.
    LaunchedEffect(player, start) {
        if (start == null || isLive) return@LaunchedEffect
        var lastPosition = -1L
        var timerLimit = stallSwitchSeconds(activePlayback.url)
        var timer = NoProgressTimer(timerLimit)
        val seekTimer = NoProgressTimer(SEEK_STALL_SECONDS)
        var afterHold = false
        while (true) {
            delay(1_000)
            val position = player.positionMs
            if (error != null || switchingSource || !hasStarted || settling) {
                timer.reset(); seekTimer.reset()
                if (settling) afterHold = true
                lastPosition = position // a seek target is not progress
                continue
            }
            if (stallSwitchSeconds(activePlayback.url) != timerLimit) {
                timerLimit = stallSwitchSeconds(activePlayback.url)
                timer = NoProgressTimer(timerLimit)
            }
            val stalled = streamStalled(hasStarted, settling, isPlaying, error != null, switchingSource, position, lastPosition)
            if (!stalled && position != lastPosition) {
                reachedMs = position; afterHold = false
                if (currentReopened && ++playedSinceReopen >= REOPEN_RECOVERED_SECONDS) currentReopened = false
            }
            lastPosition = position
            // After a seek the hold has already waited; a stream still frozen then gets the shorter limit.
            val limitReached = if (afterHold) seekTimer.tick(stalled) else timer.tick(stalled)
            if (limitReached) {
                afterHold = false
                if (!recoverSource(resumeAtMs = reachedMs)) {
                    error = failureMessage(activePlayback.url, lastSourceError, lostSourceMessage(activePlayback.url))
                }
            }
        }
    }
    // Back to the phone over Wi-Fi: on the relay, check now and then whether the phone answers on this Wi-Fi again and
    // return to it at the current position. Otherwise a title that fell back to the relay (the phone left the Wi-Fi) stays
    // there to the end, using the relay allowance and possibly the phone's mobile data although the phone is home again.
    LaunchedEffect(player, start) {
        if (start == null || isLive) return@LaunchedEffect
        while (true) {
            delay(LAN_RETURN_CHECK_MS)
            val lan = lanReturnCandidate(activePlayback.url, activePlayback.fallbackUrl) ?: continue
            if (error != null || switchingSource || !hasStarted || settling || !isPlaying) continue
            val (code, _) = probeSource(playbackHttp, lan, activePlayback.fallbackHeaders, LAN_RETURN_PROBE_MS)
            if (code == null || code !in 200..299) continue
            // switchSource resumes two seconds early (made for a stalled stream); a healthy stream continues where it is.
            if (lanReturnCandidate(activePlayback.url, activePlayback.fallbackUrl) == lan && !switchingSource) {
                switchSource(resumeAtMs = player.positionMs + 2_000)
            }
        }
    }
    // CAB-15: nothing played within the startup deadline. Try the other path once, then stop and let the viewer decide.
    LaunchedEffect(player, start) {
        if (start == null || isLive) return@LaunchedEffect
        val timer = NoProgressTimer(STARTUP_DEADLINE_SECONDS)
        while (true) {
            delay(1_000)
            if (!timer.tick(startupWaiting(loaded, hasStarted, error != null, switchingSource))) continue
            Log.w(PLAYBACK_LOG_TAG, "Nothing played within ${STARTUP_DEADLINE_SECONDS}s of opening the source")
            if (!startupSwitched) {
                startupSwitched = true
                if (switchSource()) continue
            }
            val url = activePlayback.url
            error = failureMessage(
                url, lastSourceError,
                if (url != null && isTelegramLocalUrl(url)) lostSourceMessage(url)
                else ui.getString(R.string.ui_playback_didn_t_start_check_that_your_phone_is_online__af7362),
            )
        }
    }
    // CAB-15: a failed playback stops: no sound or picture left running, and the screen no longer reports "playing".
    LaunchedEffect(error) {
        val failure = error ?: return@LaunchedEffect
        // #252: which path failed and how, so Telegram, the phone, the TV and Cablegram's server can be told apart.
        val url = activePlayback.url
        val transport = classifyTransport(url, isLive)
        app.cablegram.diagnostics.TvPlaybackProblems.report(context) { online ->
            app.cablegram.diagnostics.TvPlaybackProblem(
                transport = transport.name.lowercase(),
                telegramViaPhone = url != null && isPhoneTelegramUrl(url),
                message = failure,
                recoveryTried = recoveryTried,
                tvOnline = online,
                telegramConnection = if (transport == Transport.TELEGRAM) app.cablegram.telegram.TelegramConnectionWatch.latest else null,
            )
        }
        player.pause()
        isPlaying = false
        transition = null
        recoveryChoice = RecoveryChoice.RETRY
    }
    LaunchedEffect(transition) {
        val shown = transition ?: return@LaunchedEffect
        delay(45_000)
        if (transition == shown) transition = null
    }
    LaunchedEffect(transportNotice) {
        val notice = transportNotice ?: return@LaunchedEffect
        if (notice == WAITING_FOR_PHONE_NOTICE) return@LaunchedEffect
        delay(6_000)
        if (transportNotice == notice) transportNotice = null
    }
    LaunchedEffect(player, start, activePlayback.expiresAt) {
        if (start == null) return@LaunchedEffect
        while (true) {
            delay(60_000)
            val expiresAt = activePlayback.expiresAt?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: continue
            if (expiresAt - System.currentTimeMillis() < 120_000) {
                val renewed = onRenewPlayback() ?: continue
                if (renewed.url != null && !playbackNeedsReload(activePlayback, renewed)) {
                    // The same link and header, only a later expiry: no reload, just stop asking again every minute.
                    Log.i(PLAYBACK_LOG_TAG, "Playback renewed without a reload, expires ${renewed.expiresAt}")
                    activePlayback = activePlayback.copy(expiresAt = renewed.expiresAt)
                } else if (renewed.url != null) {
                    val renewalError = preflightPlaybackUrl(playbackHttp, renewed.url, renewed.headers)
                    if (renewalError != null) {
                        error = renewalError
                        continue
                    }
                    Log.i(PLAYBACK_LOG_TAG, "Playback renewed, reloading the player at ${player.positionMs / 1000}s")
                    val playing = player.isPlaying
                    activePlayback = renewed
                    player.load(PlayerSource(renewed.url, player.positionMs, renewed.mimeType, renewed.headers, renewed.smartSubtitles()))
                    if (!playing) player.pause()
                }
            }
        }
    }
    LaunchedEffect(player, start, activePlayback.url, activePlayback.fallbackUrl) {
        // CAB-44: a phone's LAN link lapses 15 minutes after its last request, and one long read is a single request. A HEAD
        // now and then keeps it (and the LAN fallback, while on the relay) usable for a seek after a long, uneventful stretch.
        if (start == null) return@LaunchedEffect
        val links = listOfNotNull(activePlayback.url, activePlayback.fallbackUrl).filter(::isLanStreamLink)
        if (links.isEmpty()) return@LaunchedEffect
        while (true) {
            delay(LAN_LINK_KEEPALIVE_MS)
            links.forEach { url ->
                withContext(Dispatchers.IO) {
                    runCatching { playbackHttp.newCall(Request.Builder().url(url).head().build()).execute().close() }
                }
            }
        }
    }
    LaunchedEffect(player, start) {
        if (start == null) {
            // Let the Resume button start observing focus first, or it is
            // focused without drawing its highlight.
            androidx.compose.runtime.withFrameNanos { }
            runCatching { focus.requestFocus() }
            return@LaunchedEffect
        }
        var tick = 0
        while (true) {
            delay(1_000)
            val newPos = player.positionMs
            if (newPos == currentPositionMs && !player.isPlaying) continue
            currentPositionMs = newPos
            val d = player.durationMs ?: 0L
            currentDurationMs = if (d > 0L) d else fallbackDurationMs
            tick++
            if (tick >= 6) {
                tick = 0
                val p = (player.positionMs / 1000).toInt()
                val totalD = currentDurationMs.takeIf { it > 0 }?.div(1000)?.toInt()
                // One write per tick: a parallel "playing"-only progress write used to race this
                // state write and could overwrite "paused"/"completed" on the server.
                onState(p, totalD, player.isPlaying, (player.volume * 100).toInt(), player.volume == 0f, "libvlc")
            }
        }
    }
    LaunchedEffect(remoteCommand) {
        remoteCommand?.let { c ->
            val invalid = c.validationError()
            if (invalid != null) {
                onRemoteCommandConsumed(c.id, invalid)
                return@LaunchedEffect
            }
            val outcome = runCatching {
            when (c.command) {
                "pause" -> {
                    player.pause()
                    hud = hud.copy(controlsVisible = true, overlay = OverlayMenu.CLOSED)
                    userInteractionCount++
                }
                "play" -> {
                    player.play()
                    hud = hud.copy(controlsVisible = true, overlay = OverlayMenu.CLOSED)
                    userInteractionCount++
                }
                "stop" -> exit()
                "seek" -> {
                    val deltaMs = (c.payload["seconds"]?.jsonPrimitive?.intOrNull ?: c.payload["value"]?.jsonPrimitive?.intOrNull ?: 0) * 1000L
                    player.seekTo(c.localSeekToMs?.coerceIn(0, player.durationMs ?: Long.MAX_VALUE)
                        ?: PlaybackHud.seekTargetMs(player.positionMs, deltaMs))
                    // Same feedback as a D-pad seek.
                    if (deltaMs != 0L) {
                        hud = hud.copy(seekFlashDeltaMs = deltaMs, controlsVisible = false)
                        userInteractionCount++
                    }
                }
                "volume" -> c.payload["level"]?.jsonPrimitive?.intOrNull?.let {
                    val level = it.coerceIn(0, 100)
                    lastVolume = level / 100f
                    player.volume = lastVolume
                    volumeFeedback = VolumeFeedback(level = level, muted = level == 0)
                    volumeFeedbackVersion++
                }
                "subtitle_delay" -> c.payload["delay_ms"]?.jsonPrimitive?.longOrNull?.let { ms ->
                    // Applied to what is playing now only, on top of the viewer's own subtitle delay; the saved timing
                    // is changed from the phone.
                    phoneSubtitleShiftMs = ms
                    applySubtitleDelay()
                    transportNotice = ui.getString(R.string.ui_subtitles_s_0c46b8, if (ms < 0) "−" else "+", "%.2f".format(kotlin.math.abs(ms) / 1000.0))
                }
                "reload_subtitles" -> reloadSubtitles()
                // The phone's Subtitles screen picks a track (a null id turns subtitles off).
                "subtitle_track" -> {
                    val id = c.payload["id"]?.jsonPrimitive?.contentOrNull
                    if (id == null || player.subtitleTracks.any { it.id.toString() == id }) applyEffects(listOf(HudEffect.SelectSubtitle(id)))
                }
                "mute" -> c.payload["muted"]?.jsonPrimitive?.booleanOrNull?.let {
                    if (it) {
                        lastVolume = player.volume.takeIf { v -> v > 0 } ?: lastVolume
                        player.volume = 0f
                    } else {
                        player.volume = lastVolume
                    }
                    volumeFeedback = VolumeFeedback(
                        level = (player.volume * 100).toInt().coerceIn(0, 100),
                        muted = it,
                    )
                    volumeFeedbackVersion++
                }
                "move", "select" -> {
                    val dpad = when {
                        c.command == "select" -> DpadKey.OK
                        else -> when (c.payload["direction"]?.jsonPrimitive?.content) {
                            "up" -> DpadKey.UP
                            "down" -> DpadKey.DOWN
                            "left" -> DpadKey.LEFT
                            "right" -> DpadKey.RIGHT
                            else -> null
                        }
                    }
                    if (dpad != null) {
                        userInteractionCount++
                        val (next, effects) = reducePlaybackHud(hud, dpad, 0, hudContext())
                        hud = next
                        applyEffects(effects)
                    }
                }
                "next" -> {
                    player.seekTo(player.positionMs + PlaybackHud.SEEK_STEP_MS)
                    hud = hud.copy(seekFlashDeltaMs = PlaybackHud.SEEK_STEP_MS, controlsVisible = false)
                    userInteractionCount++
                }
                "previous" -> {
                    player.seekTo(PlaybackHud.seekTargetMs(player.positionMs, -PlaybackHud.SEEK_STEP_MS))
                    hud = hud.copy(seekFlashDeltaMs = -PlaybackHud.SEEK_STEP_MS, controlsVisible = false)
                    userInteractionCount++
                }
                else -> error("Unsupported command")
            }
            }
            onRemoteCommandConsumed(c.id, if (outcome.isSuccess) null else "execution_failed")
        }
    }
    LaunchedEffect(volumeFeedbackVersion) {
        if (volumeFeedbackVersion == 0) return@LaunchedEffect
        delay(VOLUME_FEEDBACK_DURATION_MS)
        volumeFeedback = null
    }

    val displayPosition = hud.previewPositionMs ?: currentPositionMs
    val progressFraction = if (currentDurationMs > 0L) {
        (displayPosition.toFloat() / currentDurationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        player.VideoSurface(Modifier.fillMaxSize(), start != null)
        SubtitleOverlay(text = player::overlaySubtitleText, style = subtitleStyle, raised = hud.controlsVisible)
        if (start != null) {
            // Keep the player clean during playback. The brand, route, and live quality
            // information are visible only while playback is starting or the user is interacting.
            AnimatedVisibility(
                visible = !hasStarted || hud.controlsVisible || hud.seekFlashDeltaMs != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopStart),
        ) {
                Column(
                    Modifier.padding(start = 28.dp, top = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Image(
                        painter = painterResource(R.drawable.cablegram_brand_mark),
                        contentDescription = "Cablegram",
                        modifier = Modifier.height(44.dp),
                        alpha = 0.88f,
                    )
                    // Only once something plays: before that the URL is just the path being tried.
                    // While a switch is under way the badges would describe the path being left (it said "Local LAN" while
                    // the TV waited for mobile-data consent on the relay); the switch overlay explains instead.
                    if (hasStarted && !switchingSource) TransportBadge(transport = classifyTransport(activePlayback.url, isLive))
                    if (error == null && hasStarted && !switchingSource) StreamHealthBadge(streamHealth)
                }
            }
            AnimatedVisibility(
                visible = hud.seekFlashDeltaMs != null && !hud.controlsVisible,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.Center),
            ) {
                val delta = hud.seekFlashDeltaMs ?: 0L
                val seconds = (kotlin.math.abs(delta) / 1000L).toInt()
                Text(
                    text = if (delta < 0) ui.getString(R.string.ui_sec_7a04a5, seconds) else ui.getString(R.string.ui_sec_7d0a5c, seconds),
                    color = Paper,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .background(Color(0xCC10120F), RoundedCornerShape(12.dp))
                        .padding(horizontal = 28.dp, vertical = 16.dp),
                )
            }

            AnimatedVisibility(
                visible = volumeFeedback != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.CenterEnd),
            ) {
                volumeFeedback?.let { VolumeFeedbackOverlay(it) }
            }

            AnimatedVisibility(
                visible = hud.controlsVisible,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color(0xDD000000), Color(0xFA000000)),
                            ),
                        )
                        .padding(horizontal = 48.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(title, color = Paper, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        if (!isPlaying) {
                            Text(ui.getString(R.string.ui_paused_e159b0), color = Acid, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    LtrControls {
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.padding(bottom = 20.dp)) {
                            TransportButton(
                                label = "◀ 10s",
                                focused = hud.focus == ControlsFocus.REWIND && !hud.menuOpen,
                            )
                            TransportButton(
                                label = if (isPlaying) "❚❚" else "▶",
                                focused = hud.focus == ControlsFocus.PLAY_PAUSE && !hud.menuOpen,
                            )
                            TransportButton(
                                label = "10s ▶",
                                focused = hud.focus == ControlsFocus.FAST_FORWARD && !hud.menuOpen,
                            )
                        }
                    }

                    LtrControls {
                        if (hud.timelineActive) {
                            TimelinePreview(
                                positionMs = displayPosition,
                                holdMultiplier = hud.holdMultiplier,
                                scrubbingBack = (hud.previewPositionMs ?: currentPositionMs) < currentPositionMs,
                            )
                        }

                        TimelineBar(
                            progressFraction = progressFraction,
                            focused = hud.focus == ControlsFocus.TIMELINE && !hud.menuOpen,
                        )
                        Text(
                            text = ui.getString(R.string.ui_message_f1c1f8, formatTime(displayPosition), if (currentDurationMs > 0L) formatTime(currentDurationMs) else "--:--"),
                            color = Paper,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        TransportButton(
                            label = ui.getString(R.string.ui_audio_subtitles_0c57c9),
                            focused = hud.focus == ControlsFocus.AUDIO_SUBTITLES && !hud.menuOpen,
                        )
                        TransportButton(
                            label = ui.getString(R.string.ui_player_settings_d9f938),
                            focused = hud.focus == ControlsFocus.PLAYER_SETTINGS && !hud.menuOpen,
                        )
                    }
                }
            }

            if (hud.overlay == OverlayMenu.AUDIO_SUBTITLES) {
                key(trackGeneration) {
                    AudioSubtitleMenu(
                        ctx = hudContext(),
                        section = hud.menuSection,
                        index = hud.menuIndex,
                    )
                }
            }
            if (hud.overlay == OverlayMenu.PLAYER_SETTINGS) {
                PlayerSettingsMenu(
                    settings = playerSettings,
                    focusedRow = hud.settingsRow,
                    subtitleStyle = subtitleStyle,
                )
            }
        }
        // The wait carries on until the film is about to show, however long a slow source takes to open.
        val stillWaiting = waitingScreen != null && start != null && !hasStarted && !streamOpened && error == null
        if (stillWaiting) waitingScreen?.invoke()
        if (!stillWaiting && start != null && !hasStarted && error == null) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color(0xCC10120F), RoundedCornerShape(12.dp))
                    .padding(horizontal = 28.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(ui.getString(R.string.ui_starting_playback_f13f4e), color = Paper, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    ui.getString(R.string.ui_opening_the_video_file_f25019),
                    color = Paper.copy(alpha = 0.75f),
                    fontSize = 14.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
        // Held after a seek: no gray or frozen pictures, just the spinner until the decoder is clean.
        if (settling && error == null && hasStarted) {
            Box(Modifier.fillMaxSize().background(Color(0xF010120F)), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    PictureSpinner()
                    Text(
                        ui.getString(R.string.ui_getting_the_picture_ready_ef0b9b),
                        color = Paper.copy(alpha = 0.85f),
                        fontSize = 18.sp,
                        modifier = Modifier.padding(top = 18.dp),
                    )
                }
            }
        }
        // The sound plays on a black screen: say why instead of leaving it unexplained. Playback continues.
        if (struggling && !settling && error == null && hasStarted) {
            Column(
                Modifier.align(Alignment.TopCenter).padding(top = 40.dp, start = 64.dp, end = 64.dp)
                    .background(Color(0xE610120F), RoundedCornerShape(16.dp)).padding(horizontal = 28.dp, vertical = 20.dp),
            ) {
                Text(ui.getString(R.string.ui_this_tv_cannot_keep_up_with_this_video_96ad4c), color = Warning, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    ui.getString(R.string.ui_the_sound_plays_but_the_pictures_arrive_too_late_to_sh_a95878),
                    color = Paper.copy(alpha = 0.85f),
                    fontSize = 15.sp,
                    lineHeight = 21.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
        error?.let { message ->
            UnhappyScenarioFrame(eventKey = message, modifier = Modifier.align(Alignment.Center), videoUrl = errorVideoUrl) {
                Text(ui.getString(R.string.ui_playback_interrupted_b9de29), color = Coral, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Text(message, color = Paper, fontSize = 17.sp, lineHeight = 24.sp)
                Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    TransportButton(label = ui.getString(R.string.ui_retry_942087), focused = recoveryChoice == RecoveryChoice.RETRY)
                    TransportButton(label = ui.getString(R.string.ui_back_76900f), focused = recoveryChoice == RecoveryChoice.BACK)
                }
            }
        }
        // Spec 003: while the phone is asked to allow mobile data, show the Cablegram loop and what
        // to do on the phone instead of a frozen frame.
        if (error == null && transportNotice == WAITING_FOR_PHONE_NOTICE) {
            TransitionOverlay(phoneApprovalTransition(ui), Modifier.align(Alignment.Center), videoUrl = errorVideoUrl, clipPlays = !loaded)
        } else if (error == null) {
            transition?.let { TransitionOverlay(it, Modifier.align(Alignment.Center), videoUrl = if (it.warning) errorVideoUrl else null, clipPlays = !loaded) }
        }
        // The short banner is for after the handover; the full screen covers the handover itself.
        if (error == null && transition == null && transportNotice != WAITING_FOR_PHONE_NOTICE) transportNotice?.let { notice ->
            Row(
                Modifier.align(Alignment.TopCenter).padding(top = 28.dp)
                    .background(Color(0xE610120F), RoundedCornerShape(14.dp))
                    .padding(horizontal = 22.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(notice, color = Paper, fontSize = 16.sp)
            }
        }
        if (start == null) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .width(520.dp)
                    .background(PanelSoft, RoundedCornerShape(20.dp))
                    .border(1.dp, Outline, RoundedCornerShape(20.dp))
                    .padding(horizontal = 36.dp, vertical = 30.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(ui.getString(R.string.ui_continue_watching_908149), color = Paper, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Text(
                    title,
                    color = Muted,
                    fontSize = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp),
                )
                if (fallbackDurationMs > 0) {
                    Box(
                        Modifier
                            .padding(top = 20.dp)
                            .fillMaxWidth()
                            .height(4.dp)
                            .background(Outline, RoundedCornerShape(2.dp)),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth((resume.toFloat() / fallbackDurationMs).coerceIn(0.02f, 1f))
                                .fillMaxHeight()
                                .background(Cyan, RoundedCornerShape(2.dp)),
                        )
                    }
                }
                Text(
                    if (fallbackDurationMs > 0) ui.getString(R.string.ui_stopped_at_of_29e480, formatTime(resume), formatTime(fallbackDurationMs))
                    else ui.getString(R.string.ui_stopped_at_59a5a3, formatTime(resume)),
                    color = Paper.copy(alpha = 0.8f),
                    fontSize = 14.sp,
                    modifier = Modifier.padding(top = 10.dp),
                )
                Row(Modifier.padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Button(onClick = { start = resume }, modifier = Modifier.focusRequester(focus)) { Text(ui.getString(R.string.ui_resume_d640c7)) }
                    Button(onClick = { start = 0L }, colors = ButtonDefaults.colors(containerColor = PanelRaised)) { Text(ui.getString(R.string.ui_start_over_5eed7e)) }
                }
            }
        }
    }
}

/** T-net: how the stream travels — shown as a badge next to the brand mark. */
internal enum class Transport { LAN, RELAY, CLOUD, TELEGRAM, TELEGRAM_VIA_PHONE, LIVE }

private enum class StreamHealth { GOOD, OK, BAD }

private data class VolumeFeedback(val level: Int, val muted: Boolean)

@Composable
private fun VolumeFeedbackOverlay(feedback: VolumeFeedback) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val displayedLevel = feedback.level.coerceIn(0, 100)
    Column(
        modifier = Modifier
            .padding(end = 36.dp)
            .width(224.dp)
            .background(Color(0xE610120F), RoundedCornerShape(14.dp))
            .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(14.dp))
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (feedback.muted) ui.getString(R.string.ui_muted_2346f2) else ui.getString(R.string.ui_volume_b10fb9),
                color = Paper,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = if (feedback.muted) "0%" else ui.getString(R.string.ui_message_b6bb55, displayedLevel),
                color = if (feedback.muted) Coral else Acid,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Color(0x44FFFFFF)),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(displayedLevel / 100f)
                    .fillMaxHeight()
                    .background(if (feedback.muted) Coral else Acid),
            )
        }
    }
}

@Composable
private fun StreamHealthBadge(health: StreamHealth, modifier: Modifier = Modifier) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val (label, tint) = when (health) {
        StreamHealth.GOOD -> ui.getString(R.string.ui_stream_quality_good_4e325d) to Color(0xFF4ADE80)
        StreamHealth.OK -> ui.getString(R.string.ui_stream_quality_ok_095e1f) to Color(0xFFFBBF24)
        StreamHealth.BAD -> ui.getString(R.string.ui_stream_quality_poor_7b7238) to Color(0xFFF87171)
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xCC10120F))
            .border(1.dp, tint.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("●", color = tint, fontSize = 13.sp)
        Text(label, color = Paper.copy(alpha = 0.9f), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun TransportBadge(transport: Transport, modifier: Modifier = Modifier) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val (label, icon, tint) = when (transport) {
        Transport.LAN -> Triple(ui.getString(R.string.ui_local_lan_3cd048), "⌂", Color(0xFF4ADE80))
        Transport.RELAY -> Triple(ui.getString(R.string.ui_relay_c226b0), "⇄", Color(0xFFFBBF24))
        Transport.CLOUD -> Triple(ui.getString(R.string.ui_cloud_b977b9), "☁", Color(0xFF8B9DF8))
        Transport.TELEGRAM -> Triple("Telegram", "✈", Color(0xFF2AABEE))
        Transport.TELEGRAM_VIA_PHONE -> Triple(ui.getString(R.string.ui_telegram_via_phone_6802a7), "✈", Color(0xFF2AABEE))
        Transport.LIVE -> Triple(ui.getString(R.string.ui_live_b64ac0), "◉", Color(0xFFF87171))
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xCC10120F))
            .border(1.dp, tint.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(icon, color = tint, fontSize = 13.sp)
        Text(
            label,
            color = Paper.copy(alpha = 0.9f),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * Where the bytes come from, read from the playback URL: Telegram first (this TV's own session on loopback, or the phone's
 * session over the LAN), then the Cablegram relay, then the home network, and any other public host is cloud storage.
 * Telegram through the phone and the relay is shown as the relay it travels over.
 */
internal fun classifyTransport(url: String?, isLive: Boolean): Transport {
    if (isLive) return Transport.LIVE
    if (url.isNullOrBlank()) return Transport.CLOUD
    return when {
        isTelegramLocalUrl(url) -> Transport.TELEGRAM
        isRelayUrl(url) -> Transport.RELAY
        isPhoneTelegramUrl(url) -> Transport.TELEGRAM_VIA_PHONE
        // Drive goes through this TV's own proxy on 127.0.0.1, which is not the home network.
        isCloudLocalUrl(url) -> Transport.CLOUD
        (url.startsWith("http://") || url.startsWith("https://")) && !isPublicHost(url) -> Transport.LAN
        else -> Transport.CLOUD
    }
}

/** True if the host looks like a public internet host (has a dot-shaped TLD), not a LAN address. */
private fun isPublicHost(url: String): Boolean {
    val host = runCatching {
        java.net.URI(url).host
    }.getOrNull() ?: return false
    // Raw IPv4 of a LAN router/phone (192.168/10./172.16-31/127.) counts as local.
    if (Regex("(^|\\.)(10|127)\\.|^192\\.168\\.|^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(host)) return false
    if (host.endsWith(".local")) return false
    // Bare hostnames without a dot (e.g. "phone") are LAN too.
    return host.contains(".")
}

@Composable
private fun TransportButton(label: String, focused: Boolean) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (focused) Acid else Color(0x33FFFFFF), shape)
            .then(if (focused) Modifier.border(2.dp, Paper, shape) else Modifier)
            .padding(horizontal = 22.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (focused) Ink else Paper,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun TimelineBar(progressFraction: Float, focused: Boolean) {
    Box(modifier = Modifier.fillMaxWidth().height(if (focused) 28.dp else 18.dp), contentAlignment = Alignment.CenterStart) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (focused) 8.dp else 6.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color(0x55FFFFFF)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progressFraction)
                    .fillMaxHeight()
                    .background(if (focused) Acid else Paper),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth(progressFraction)
                .height(if (focused) 28.dp else 18.dp),
            contentAlignment = Alignment.CenterEnd,
        ) {
            Box(
                modifier = Modifier
                    .size(if (focused) 22.dp else 14.dp)
                    .offset(x = 8.dp)
                    .clip(CircleShape)
                    .background(Acid)
                    .then(if (focused) Modifier.border(2.dp, Paper, CircleShape) else Modifier),
            )
        }
    }
}

@Composable
private fun TimelinePreview(positionMs: Long, holdMultiplier: Int, scrubbingBack: Boolean) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(bottom = 12.dp)) {
        Box(
            modifier = Modifier
                .width(220.dp)
                .height(124.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF2A2E28))
                .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(ui.getString(R.string.ui_preview_324b13), color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Text(formatTime(positionMs), color = Paper, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                if (holdMultiplier > 1) {
                    val arrows = if (scrubbingBack) "◀◀" else "▶▶"
                    Text(ui.getString(R.string.ui_x_db967f, arrows, (holdMultiplier).toString()), color = Acid, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun AudioSubtitleMenu(ctx: PlaybackHudContext, section: MenuSection, index: Int) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .padding(horizontal = 48.dp, vertical = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 360.dp, max = 640.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(16.dp))
                .background(Panel)
                .padding(28.dp),
        ) {
            Text(ui.getString(R.string.ui_audio_subtitles_ee0b9b), color = Paper, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(20.dp))
            MenuSectionBlock(
                title = ui.getString(R.string.ui_audio_bc1b88),
                options = menuOptions(MenuSection.AUDIO, ctx),
                selectedId = ctx.selectedAudioId,
                focused = section == MenuSection.AUDIO,
                focusedIndex = if (section == MenuSection.AUDIO) index else -1,
                fillRemaining = false,
            )
            Spacer(Modifier.height(18.dp))
            MenuSectionBlock(
                title = ui.getString(R.string.ui_subtitles_0ee695),
                options = menuOptions(MenuSection.SUBTITLES, ctx),
                selectedId = ctx.selectedSubtitleId,
                focused = section == MenuSection.SUBTITLES,
                focusedIndex = if (section == MenuSection.SUBTITLES) index else -1,
                fillRemaining = true,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun PlayerSettingsMenu(settings: PlayerSettingsPreference, focusedRow: SettingsRow, subtitleStyle: SubtitleStyle) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .padding(horizontal = 48.dp, vertical = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        // Nine rows do not fit a TV screen: the panel scrolls, keeping the focused row in view.
        val scroll = androidx.compose.foundation.rememberScrollState()
        Column(
            modifier = Modifier
                .widthIn(min = 420.dp, max = 640.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Panel)
                .verticalScroll(scroll)
                .padding(28.dp),
        ) {
            Text(ui.getString(R.string.ui_player_settings_d9f938), color = Paper, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(
                ui.getString(R.string.ui_left_right_to_adjust_42fa43),
                color = Muted,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 6.dp, bottom = 20.dp),
            )
            SettingRow(
                title = ui.getString(R.string.ui_playback_speed_4b2f5d),
                value = PlayerSettings.formatSpeed(settings.playbackSpeed),
                focused = focusedRow == SettingsRow.SPEED,
            )
            SettingRow(
                title = ui.getString(R.string.ui_aspect_ratio_556f85),
                value = when (settings.aspectRatio) {
                    app.cablegram.player.PlayerAspectRatio.FIT -> ui.getString(R.string.ui_fit_9f872e)
                    app.cablegram.player.PlayerAspectRatio.FILL -> ui.getString(R.string.ui_fill_033955)
                    app.cablegram.player.PlayerAspectRatio.CROP -> ui.getString(R.string.ui_crop_98caf7)
                    app.cablegram.player.PlayerAspectRatio.ZOOM -> ui.getString(R.string.ui_zoom_509c51)
                    else -> settings.aspectRatio.label
                },
                focused = focusedRow == SettingsRow.ASPECT,
            )
            SettingRow(
                title = ui.getString(R.string.ui_audio_delay_f1f2f5),
                value = PlayerSettings.formatDelay(settings.audioDelayMs),
                focused = focusedRow == SettingsRow.AUDIO_DELAY,
            )
            SettingRow(
                title = ui.getString(R.string.ui_subtitle_delay_825119),
                value = PlayerSettings.formatDelay(settings.subtitleDelayMs),
                focused = focusedRow == SettingsRow.SUBTITLE_DELAY,
            )
            Text(
                ui.getString(R.string.subtitle_style_heading),
                color = Muted,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
            )
            SettingsRow.entries.filter { it.subtitleField != null }.forEach { row ->
                val field = row.subtitleField!!
                SettingRow(
                    title = ui.getString(subtitleStyleFieldName(field)),
                    value = ui.getString(subtitleStyleValueName(subtitleStyle, field)),
                    focused = focusedRow == row,
                )
            }
        }
    }
}

@Composable
private fun SettingRow(title: String, value: String, focused: Boolean) {
    val bring = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    LaunchedEffect(focused) { if (focused) bring.bringIntoView() }
    Row(
        modifier = Modifier
            .bringIntoViewRequester(bring)
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (focused) Acid else Color.Transparent)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = if (focused) Ink else Paper, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text(
            text = if (focused) "◀  $value  ▶" else value,
            color = if (focused) Ink else Paper,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun MenuSectionBlock(
    title: String,
    options: List<HudTrack>,
    selectedId: String?,
    focused: Boolean,
    focusedIndex: Int,
    fillRemaining: Boolean,
    modifier: Modifier = Modifier,
) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val listState = rememberLazyListState()
    LaunchedEffect(focused, focusedIndex, options.size) {
        if (focused && focusedIndex in options.indices) {
            listState.animateScrollToItem(focusedIndex)
        }
    }
    Column(modifier) {
        Text(title, color = Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 8.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .then(if (fillRemaining) Modifier.weight(1f) else Modifier.heightIn(max = 160.dp)),
            contentPadding = PaddingValues(bottom = 20.dp),
        ) {
            itemsIndexed(options, key = { i, option -> "${option.id ?: "off"}-$i" }) { i, option ->
                val isFocused = focused && i == focusedIndex
                val isSelected = option.id == selectedId
                Text(
                    text = ui.getString(R.string.ui_message_6c5b82, if (isSelected) "●  " else "    ", if (option.id == null) ui.getString(R.string.ui_off_ca7981) else option.label),
                    color = if (isFocused) Ink else Paper,
                    fontSize = 16.sp,
                    fontWeight = if (isSelected || isFocused) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (isFocused) Acid else Color.Transparent)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun HoldPlaybackSession(
    player: CableGramPlayer,
    sessionActive: Boolean,
    onInterrupted: () -> Unit,
) {
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(view, sessionActive) {
        val window = generateSequence(view.context) { (it as? android.content.ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()?.window
        if (sessionActive) {
            view.keepScreenOn = true
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            view.keepScreenOn = false
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    DisposableEffect(lifecycleOwner, player, sessionActive) {
        if (!sessionActive) return@DisposableEffect onDispose {}

        fun interruptPlayback() {
            if (!player.isPlaying) return
            player.pause()
            onInterrupted()
        }

        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) interruptPlayback()
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        val audioManager = view.context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                interruptPlayback()
            }
        }
        val focusRequest = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
                .also { audioManager.requestAudioFocus(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            null
        }

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest)
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(focusListener)
            }
        }
    }
}

private const val PLAYBACK_LOG_TAG = "CableGramPlayback"
private const val VOLUME_FEEDBACK_DURATION_MS = 1_800L
/** A run of subtitle look changes settles this long before the film reopens with it. */
private const val SUBTITLE_LOOK_SETTLE_MS = 1_500L

internal fun playbackUrlForLog(url: String): String {
    val parsed = try {
        java.net.URI(url)
    } catch (_: Exception) {
        return "<unparseable-playback-url>"
    }
    val host = parsed.host ?: return "<unparseable-playback-url>"
    val path = parsed.rawPath ?: parsed.path.orEmpty()
    val query = parsed.rawQuery
        ?.split("&")
        ?.filter { it.isNotEmpty() }
        ?.joinToString("&") { part ->
            val name = part.substringBefore("=")
            if (name in setOf("sig", "u", "token", "pass", "rt", STREAM_LINK_PARAM)) "$name=redacted" else part
        }
        .orEmpty()
    return buildString {
        append(parsed.scheme)
        append("://")
        append(host)
        if (parsed.port != -1) {
            append(':')
            append(parsed.port)
        }
        append(path)
        if (query.isNotEmpty()) {
            append('?')
            append(query)
        }
    }
}

private const val STALL_SWITCH_SECONDS = 10
private const val TELEGRAM_STALL_SWITCH_SECONDS = 25
private const val PREMATURE_END_MARGIN_MS = 5_000L
/** How often a title playing through the relay checks whether the phone answers on this Wi-Fi again. */
internal const val LAN_RETURN_CHECK_MS = 60_000L
private const val LAN_RETURN_PROBE_MS = 3_000L
/** #252: how long the path that was playing gets to answer before it is re-opened. */
private const val REOPEN_PROBE_MS = 5_000L
/** A re-opened path that played this long may be re-opened again after another stall. */
private const val REOPEN_RECOVERED_SECONDS = 15

/**
 * The LAN path to return to: only while playing through the relay with the phone's address on this Wi-Fi as the other path
 * (its own file, or a Telegram title the phone streams). Never a cloud URL, the TV's own Telegram, or another relay URL.
 */
internal fun lanReturnCandidate(current: String?, fallback: String?): String? =
    fallback?.takeIf {
        current != null && isRelayUrl(current) && !isRelayUrl(it) &&
            classifyTransport(it, isLive = false).let { t -> t == Transport.LAN || t == Transport.TELEGRAM_VIA_PHONE }
    }

internal const val WAITING_FOR_PHONE_NOTICE = "Waiting for your phone to allow streaming over mobile data…"

/** A rotating arc: the wait after a seek, while the decoder catches up. */
@Composable
private fun PictureSpinner() {
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "picture-spinner")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(900, easing = androidx.compose.animation.core.LinearEasing),
        ),
        label = "picture-spinner-angle",
    )
    androidx.compose.foundation.Canvas(Modifier.size(64.dp)) {
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = 6.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawArc(color = Color(0x33FFFFFF), startAngle = 0f, sweepAngle = 360f, useCenter = false, style = stroke)
        drawArc(color = Color.White, startAngle = angle, sweepAngle = 100f, useCenter = false, style = stroke)
    }
}

internal fun isRelayUrl(url: String): Boolean = url.contains("/relay/v1/")

/**
 * A phone's short-lived LAN stream link (CAB-44): as the phone serves it, or (CAB-48) through the TV's local proxy that
 * pins the phone's certificate, `http://127.0.0.1:<port>/lan/<id>/...`.
 */
internal fun isLanStreamLink(url: String): Boolean =
    isLanProxyUrl(url) || (!isRelayUrl(url) && url.toHttpUrlOrNull()?.queryParameter(STREAM_LINK_PARAM) != null)

internal fun isLanProxyUrl(url: String): Boolean = url.startsWith("http://127.0.0.1:") && LAN_PROXY_PATH.containsMatchIn(url)

private val LAN_PROXY_PATH = Regex("^http://127\\.0\\.0\\.1:\\d+/lan/[0-9a-f]+/")

/** Well inside the 15 minutes a phone keeps an unused link. */
private const val LAN_LINK_KEEPALIVE_MS = 5 * 60_000L

/** This TV's own Telegram session, served on 127.0.0.1 (spec 004 T009). */
internal fun isTelegramLocalUrl(url: String): Boolean = url.startsWith("http://127.0.0.1:") && url.contains("/tg/")

/** The household's own cloud storage (Drive), served on 127.0.0.1 by CloudStreamServer, which adds the token (spec 006). */
internal fun isCloudLocalUrl(url: String): Boolean = url.startsWith("http://127.0.0.1:") && url.contains("/cloud/")

/** A request for the household's own cloud storage: it carries the bearer token, or the local stream adds it. */
private fun isCloudSource(url: String, headers: Map<String, String>): Boolean =
    isCloudLocalUrl(url) || headers.keys.any { it.equals("Authorization", ignoreCase = true) }

/** A Telegram title streamed by the phone's session, over the LAN or the relay (spec 004 US8). */
internal fun isPhoneTelegramUrl(url: String): Boolean {
    // The phone serves `/telegram/<unique file id>`, the relay forwards it as `/relay/v1/p/<phone>/telegram/<id>`.
    val path = runCatching { java.net.URI(url).rawPath }.getOrNull() ?: return false
    return PHONE_TELEGRAM_PATH.matches(path)
}

private val PHONE_TELEGRAM_PATH = Regex("(/relay/v1/p/[^/]+|/lan/[0-9a-f]+)?/telegram/[A-Za-z0-9_-]+")

/** Telegram delivers the first bytes in seconds and may pause while it fetches the next window. */
internal fun stallSwitchSeconds(url: String?): Int = if (url != null && isTelegramLocalUrl(url)) TELEGRAM_STALL_SWITCH_SECONDS else STALL_SWITCH_SECONDS

internal fun lostSourceMessage(url: String?): String =
    if (url != null && isTelegramLocalUrl(url)) "Telegram didn't deliver the video. Check the TV's internet connection, then try again."
    else "Lost the connection to your phone. Check that it's online with Cablegram open, then try again."

/**
 * What to tell the viewer when no path is left. [otherPath] says why the second path failed. For Telegram on this TV
 * that is the phone, which was only the backup: blaming it sent people to a phone that had nothing to do with it.
 */
internal fun failureMessage(url: String?, otherPath: String?, own: String): String =
    if (url != null && isTelegramLocalUrl(url)) own else otherPath ?: own

internal fun transportNoticeFor(url: String): String = when {
    isTelegramLocalUrl(url) -> "Playing straight from Telegram"
    isPhoneTelegramUrl(url) && isRelayUrl(url) -> "Playing your Telegram video through your phone and the Cablegram relay"
    isPhoneTelegramUrl(url) -> "Playing your Telegram video through your phone"
    isRelayUrl(url) -> "Your phone isn't on this Wi‑Fi — streaming through the Cablegram relay"
    else -> "Back on your home Wi‑Fi — streaming directly from your phone"
}

/** What the viewer can do when the relay refuses (spec 003, contracts/relay-protocol.md). */
internal fun relayMessage(code: Int?, error: String?, telegram: Boolean = false): String = when {
    // A 5xx without the relay's own error code comes from the proxy: the relay service is down.
    error == null && code != null && code >= 500 -> "Cablegram's relay isn't reachable right now. Put the phone and TV on the same Wi‑Fi, or try again in a few minutes."
    // Connected to the relay, but no answer in time: the relay was waiting on the phone, so the TV's internet is fine.
    code == null && error == NO_RESPONSE -> "Your phone didn't respond. Check that Cablegram is open on the phone."
    code == null -> "Can't reach Cablegram from this TV. Check the TV's internet connection."
    error == "phone_offline" -> "Your phone isn't reachable. Open Cablegram on the phone and check that it has internet."
    error == "mobile_data_not_allowed" -> "Your phone is on mobile data, and streaming over mobile data is turned off in Cablegram's settings on the phone."
    error == "relay_email_unverified" -> "Free relay needs a confirmed email. Open Cablegram on your phone and confirm your email in Settings, or use the same Wi‑Fi."
    error == "relay_free_device_limit" -> "Free relay isn't available: your phone already gives free relay to other Cablegram accounts. Use the same Wi‑Fi, or upgrade your plan."
    error == "relay_quota_exceeded" -> "This month's relay traffic is used up. Put the phone and TV on the same Wi‑Fi, or upgrade your plan."
    error == "relay_streams_exceeded" -> "Too many relay streams are running on your account. Stop one and try again."
    error == "phone_timeout" || error == "phone_disconnected" || code == 502 || code == 504 -> "Your phone didn't respond. Check that Cablegram is open on the phone."
    else -> preflightMessage(code, telegram = telegram, error = error)
}

/** Status and relay error code of a small Range request; status null when unreachable. */
internal suspend fun probeSource(client: OkHttpClient, url: String, headers: Map<String, String>, timeoutMs: Long): Pair<Int?, String?> =
    withContext(Dispatchers.IO) {
        // Whether the request reached the server: a timeout after that is the far side (the phone) not answering,
        // not this TV being offline.
        var connected = false
        try {
            val quick = client.newBuilder()
                .connectTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                .eventListener(object : okhttp3.EventListener() {
                    override fun connectionAcquired(call: okhttp3.Call, connection: okhttp3.Connection) { connected = true }
                })
                .build()
            val request = Request.Builder().url(url).header("Range", "bytes=0-1")
            headers.forEach { (name, value) ->
                if (name.matches(Regex("[A-Za-z0-9-]+")) && !value.contains('\n') && !value.contains('\r')) request.header(name, value)
            }
            quick.newCall(request.build()).execute().use { response ->
                if (response.isSuccessful) return@use response.code to null
                val code = runCatching {
                    kotlinx.serialization.json.Json.parseToJsonElement(response.body?.string().orEmpty())
                        .let { (it as? kotlinx.serialization.json.JsonObject)?.get("error")?.jsonPrimitive?.content }
                }.getOrNull()
                runCatching { Log.w(PLAYBACK_LOG_TAG, "Source probe HTTP ${response.code} ${code ?: ""} ${playbackUrlForLog(url)}") }
                response.code to code
            }
        } catch (error: Exception) {
            runCatching { Log.w(PLAYBACK_LOG_TAG, "Source probe failed ${playbackUrlForLog(url)}: ${error.javaClass.simpleName}${if (connected) " after connecting" else ""}") }
            null to if (connected && error is java.io.InterruptedIOException) NO_RESPONSE else null
        }
    }

/** [probeSource]'s error when the server took the request but sent nothing back in time. */
internal const val NO_RESPONSE = "no_response"

/**
 * Null when [url] can be played now, else the message to show. LAN gets a single short probe when
 * [quick] (a relay path exists); the relay waits while the phone asks about mobile data.
 */
internal suspend fun reachableSource(
    client: OkHttpClient,
    url: String,
    headers: Map<String, String>,
    quick: Boolean,
    onNotice: (String?) -> Unit,
): String? {
    // The local Telegram stream answers only once Telegram has delivered the first bytes (seconds); the
    // player itself reports a failure, which switches to the next source.
    if (isTelegramLocalUrl(url)) return null
    if (!isRelayUrl(url)) {
        // Drive's first byte can take longer than the LAN probe allows; a slow answer is not an unreachable phone.
        if (!quick || isCloudLocalUrl(url)) return preflightPlaybackUrl(client, url, headers)
        val (code, error) = probeSource(client, url, headers, 3_000)
        val cloud = isCloudSource(url, headers)
        return if (code != null && code in 200..299) null
        else if (cloud) preflightMessage(code ?: 0, cloud = true).takeIf { code != null } ?: "Can't reach your cloud storage right now."
        // The phone answered for a Telegram title: say what it said (#252), not that it can't be reached.
        else if (code != null && isPhoneTelegramUrl(url)) preflightMessage(code, telegram = true, error = error)
        else "Can't reach your phone on this Wi‑Fi."
    }
    repeat(40) {
        val (code, error) = probeSource(client, url, headers, 12_000)
        if (code != null && code in 200..299) {
            onNotice(null)
            return null
        }
        if (error != "mobile_data_pending") {
            onNotice(null)
            return relayMessage(code, error, telegram = isPhoneTelegramUrl(url))
        }
        onNotice(WAITING_FOR_PHONE_NOTICE)
        delay(3_000)
    }
    onNotice(null)
    return "Your phone didn't allow streaming over mobile data."
}

/**
 * What the viewer can do about a failed stream, instead of a bare "HTTP 404". [telegram]: a Telegram title the phone
 * streams from its own session, which is never a file on the phone (#252); [error] is the phone's error code.
 */
internal fun preflightMessage(code: Int, cloud: Boolean = false, telegram: Boolean = false, error: String? = null): String = when {
    // A request that carries a bearer token is for the household's own cloud storage (Google Drive), not the phone.
    cloud && code == 404 -> "This video is no longer in your cloud storage. Remove it from the library or save it again."
    cloud && code == 401 -> "Your cloud storage needs you to sign in again. Open Storage on the phone."
    cloud && (code == 403 || code == 429) -> "Your cloud storage is limiting downloads of this video. Try again in a little while."
    cloud -> "Your cloud storage couldn't send this video (error $code). Try again in a moment."
    error == "telegram_not_signed_in" -> "Telegram isn't connected on this TV or your phone."
    telegram && error == "telegram_unavailable" -> "Your phone couldn't reach Telegram just now. Check that the phone is online, then try again."
    telegram && error == "telegram_not_found" -> "This video is no longer in your Telegram library channel. Remove it from the library, or post it to the channel again."
    // A phone from before #252 also answered 404 when it could not check.
    telegram && code == 404 -> "Your phone couldn't find this Telegram video. Check that it's still in your library channel, then try again."
    telegram && code >= 500 -> "Your phone couldn't send this Telegram video (error $code). Try again in a moment."
    code == 404 -> "This video isn't on your phone anymore. Import it again on the phone, or remove it from the library."
    code == 401 || code == 403 -> "Your phone didn't allow this playback. Open Cablegram on the phone and try again."
    else -> "Your phone couldn't send this video (error $code). Try again in a moment."
}

private suspend fun preflightPlaybackUrl(client: OkHttpClient, url: String, headers: Map<String, String> = emptyMap()): String? {
    var lastError: String? = null
    repeat(5) { attempt ->
        lastError = withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder().url(url).header("Range", "bytes=0-1")
                headers.forEach { (name, value) ->
                    if (name.matches(Regex("[A-Za-z0-9-]+")) && !value.contains('\n') && !value.contains('\r')) {
                        request.header(name, value)
                    }
                }
                client.newCall(request.build()).execute().use { response ->
                    val safeUrl = playbackUrlForLog(url)
                    if (response.isSuccessful) {
                        Log.i(PLAYBACK_LOG_TAG, "Playback preflight HTTP ${response.code} $safeUrl")
                        null
                    } else {
                        Log.e(PLAYBACK_LOG_TAG, "Playback preflight HTTP ${response.code} $safeUrl")
                        val error = runCatching {
                            kotlinx.serialization.json.Json.parseToJsonElement(response.body?.string().orEmpty())
                                .let { (it as? kotlinx.serialization.json.JsonObject)?.get("error")?.jsonPrimitive?.content }
                        }.getOrNull()
                        preflightMessage(response.code, cloud = isCloudSource(url, headers), telegram = isPhoneTelegramUrl(url), error = error)
                    }
                }
            } catch (error: Exception) {
                Log.e(
                    PLAYBACK_LOG_TAG,
                    "Playback preflight failed ${playbackUrlForLog(url)}: ${error.message ?: error.javaClass.simpleName}",
                )
                if (isCloudSource(url, headers)) "Can't reach your cloud storage right now."
                else "Can't reach your phone. Make sure it's on the same Wi-Fi with Cablegram open, then try again."
            }
        }
        if (lastError == null) return null
        if (attempt == 4) return lastError
        delay(400L * (attempt + 1))
    }
    return lastError
}

private fun formatTime(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}

/** What the TV says while it moves a title between paths (spec 003). */
internal data class SourceTransition(val eyebrow: String, val title: String, val body: String, val footnote: String? = null, val warning: Boolean = true)

internal fun phoneApprovalTransition(resources: android.content.res.Resources) = SourceTransition(
    eyebrow = resources.getString(R.string.ui_phone_not_on_this_wi_fi_f08589),
    title = resources.getString(R.string.ui_allow_streaming_on_your_phone_394ad4),
    body = resources.getString(R.string.ui_your_phone_isn_t_on_the_same_wi_fi_as_this_tv_so_cable_a08076),
    footnote = resources.getString(R.string.ui_on_your_phone_open_the_cablegram_notification_and_tap__c5d631),
)

internal fun transitionTo(url: String, atStart: Boolean = false, resources: android.content.res.Resources): SourceTransition = when {
    isTelegramLocalUrl(url) -> SourceTransition(
        eyebrow = resources.getString(R.string.ui_switching_source_1ede8f),
        title = resources.getString(R.string.ui_continuing_straight_from_telegram_fbf398),
        body = resources.getString(R.string.ui_playback_continues_from_where_you_were_using_this_tv_s_344891),
        warning = false,
    )
    isPhoneTelegramUrl(url) -> SourceTransition(
        eyebrow = resources.getString(R.string.ui_switching_source_1ede8f),
        title = resources.getString(R.string.ui_continuing_through_your_phone_bd43fe),
        body = resources.getString(R.string.ui_telegram_was_too_slow_on_this_tv_so_your_phone_fetches_ad106b),
    )
    isRelayUrl(url) && atStart -> SourceTransition(
        eyebrow = resources.getString(R.string.ui_connecting_through_the_relay_a3dfc7),
        title = resources.getString(R.string.ui_reaching_your_phone_over_the_internet_f54b1f),
        body = resources.getString(R.string.ui_your_phone_and_this_tv_aren_t_on_the_same_wi_fi_so_cab_29145c),
    )
    isRelayUrl(url) -> SourceTransition(
        eyebrow = resources.getString(R.string.ui_wi_fi_connection_lost_591289),
        title = resources.getString(R.string.ui_switching_to_the_cablegram_relay_79ead3),
        body = resources.getString(R.string.ui_your_phone_left_this_wi_fi_playback_continues_through__120c29),
    )
    else -> SourceTransition(
        eyebrow = resources.getString(R.string.ui_back_on_your_wi_fi_b6047e),
        title = resources.getString(R.string.ui_switching_back_to_your_phone_56a1f2),
        body = resources.getString(R.string.ui_your_phone_is_on_this_wi_fi_again_so_playback_continue_b85633),
        warning = false,
    )
}

/**
 * Full-screen handover: the Cablegram loop and what is happening, instead of a frozen frame. The loop stops
 * ([clipPlays] false) once the film is loaded: on some TVs (a Xiaomi) a clip still playing, even muted, leaves the
 * film starting under it without sound.
 */
@Composable
internal fun TransitionOverlay(transition: SourceTransition, modifier: Modifier = Modifier, videoUrl: String? = null, clipPlays: Boolean = true) {
    val loopUrl = remember(transition, videoUrl) { videoUrl ?: if (transition.warning) null else app.cablegram.data.getRandomLoadingVideoUrl() }
    Box(
        modifier.fillMaxSize().background(Color(0xFF0B0D10)),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 64.dp),
            horizontalArrangement = Arrangement.spacedBy(48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.weight(1f).aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xFF15181D)),
            ) { if (loopUrl == null) ErrorAnimation(transition) else SignatureVideo(loopUrl.takeIf { clipPlays }, muted = true) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(transition.eyebrow, color = Color(0xFFF3B86A), fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
                Text(transition.title, color = Paper, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Text(transition.body, color = Paper.copy(alpha = 0.8f), fontSize = 17.sp, lineHeight = 24.sp)
                transition.footnote?.let { Text(it, color = Paper.copy(alpha = 0.65f), fontSize = 15.sp, lineHeight = 22.sp) }
            }
        }
    }
}
