package app.cablegram.phone

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val hubJson = Json { ignoreUnknownKeys = true }

/** The steps of the quick timing buttons, in milliseconds. */
internal val QUICK_TIMING_STEPS = listOf(-1000L, -250L, 250L, 1000L)
/** The TV and the server take at most ten minutes either way. */
internal fun nextTimingMs(current: Long, delta: Long): Long = (current + delta).coerceIn(-600_000L, 600_000L)
/** A save waits this long after the last tap, so a run of taps is one save (and one reload on the TV). */
internal const val TIMING_SAVE_DELAY_MS = 1_500L

/** Which subtitle the quick timing changes. */
internal sealed interface TimingTarget {
    /** The saved Cablegram subtitle: its offset is saved with /sync, keeping its drift fix (scale). */
    data class Saved(val id: String, val scale: Double) : TimingTarget
    /** A track inside the video file, as the TV reported it. */
    data class Embedded(val key: String) : TimingTarget
}

/**
 * What the quick timing adjusts: the track inside the file that the TV shows, else the saved Cablegram subtitle (when
 * the TV shows it, reports nothing, or nothing plays). Null when there is nothing to adjust.
 */
internal fun timingTarget(playingHere: Boolean, tvSubtitle: TvSubtitle?, saved: SavedSubtitleTiming?): TimingTarget? = when {
    playingHere && tvSubtitle?.kind == "embedded" -> tvSubtitle.key?.let { TimingTarget.Embedded(it) }
    playingHere && tvSubtitle?.kind == "off" -> null
    saved != null -> TimingTarget.Saved(saved.id, saved.scale)
    else -> null
}

/** The film page's single entry to subtitles: what is saved now, and the way into the Subtitles screen. */
@Composable
internal fun SubtitlesRow(viewModel: PhoneViewModel, item: LibraryItem, enabled: Boolean) {
    val summary = viewModel.savedSubtitle ?: stringResource(R.string.subtitle_hub_row_summary)
    OutlinedButton(
        onClick = { viewModel.subtitleHubOpen = true }, enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).maestro(MaestroIds.DETAIL_SUBTITLES),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Icon(Icons.Default.Subtitles, null)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.subtitle_hub_title), fontWeight = FontWeight.SemiBold)
            Text(summary, color = VlcMuted, style = MaterialTheme.typography.bodySmall, maxLines = 1)
        }
        Icon(Icons.Default.ChevronRight, null)
    }
}

/**
 * Everything about one title's subtitles in one place (#244 follow-up): which subtitle (find, attach, remove, or pick
 * one on the TV), its timing, and the look. While the title plays on a TV, a timing tap changes it there at once and is
 * saved a moment later; the phone preview opens only when asked.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubtitleHub(viewModel: PhoneViewModel, item: LibraryItem, onClose: () -> Unit) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    val token = viewModel.accountTokenOrNull()
    val playingHere = viewModel.paired && viewModel.nowPlaying?.id == item.id
    val tvSubtitle = viewModel.tvSubtitle.takeIf { playingHere }
    val tvTracks = viewModel.tvSubtitleTracks.takeIf { playingHere }
    // Reloaded when the saved subtitle changes (found, attached, removed or re-timed elsewhere).
    var saved by remember(item.id) { mutableStateOf<SavedSubtitleTiming?>(null) }
    var embeddedTimings by remember(item.id) { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var loaded by remember(item.id) { mutableStateOf(false) }
    // Bumped when the phone preview closes: a fine-tune made there must be the start of the next quick tap.
    var reload by remember(item.id) { mutableStateOf(0) }
    // The reload whose data has arrived: the timing buttons restart from it, not from the bump, which would start
    // them from the offset loaded before the preview.
    var loadedReload by remember(item.id) { mutableStateOf(0) }
    LaunchedEffect(item.id, viewModel.savedSubtitle, reload) {
        val generation = reload
        val t = token ?: run { loaded = true; loadedReload = generation; return@LaunchedEffect }
        runCatching {
            val list = hubJson.decodeFromString<SavedSubtitleList>(viewModel.subtitleRequest("playback/item/${item.id}", t))
            embeddedTimings = list.embeddedTimings.associate { it.track to it.offsetMs }
            saved = list.subtitles.firstOrNull { it.trackId.isNotEmpty() }?.let { s ->
                hubJson.decodeFromString<SavedSubtitleTiming>(viewModel.subtitleRequest("${s.trackId}/timing", t))
            }
        }
        loaded = true
        loadedReload = generation
    }
    var styling by remember { mutableStateOf(false) }
    BackHandler(onBack = onClose)

    Column(
        Modifier.fillMaxSize().background(VlcBlack).verticalScroll(rememberScrollState()).padding(20.dp).maestroRoot(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        TextButton(onClick = onClose, modifier = Modifier.maestro(MaestroIds.SUBTITLE_HUB_BACK)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, null); Spacer(Modifier.width(8.dp)); Text(ui.getString(R.string.ui_back_76900f))
        }
        Column {
            Text(stringResource(R.string.subtitle_hub_title), color = Color.White, style = MaterialTheme.typography.headlineSmall)
            Text(item.title, color = VlcMuted)
        }

        // Which subtitle: the one on the TV now (and the others to switch to), then the saved Cablegram subtitle.
        SectionCard(stringResource(R.string.subtitle_hub_subtitle)) {
            if (playingHere && tvSubtitle != null) {
                Text(stringResource(R.string.subtitle_hub_on_tv, viewModel.nowPlayingTvName, tvLabel(tvSubtitle)), color = Color.White)
                if (tvTracks != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(selected = tvSubtitle.kind == "off", onClick = { viewModel.selectTvSubtitle(null) },
                        label = { Text(stringResource(R.string.subtitle_hub_off)) }, modifier = Modifier.maestro("subtitle_hub_track_off"))
                    tvTracks.forEach { track ->
                        FilterChip(selected = track.id == tvSubtitle.id, onClick = { viewModel.selectTvSubtitle(track.id) },
                            label = { Text(tvLabel(track)) }, modifier = Modifier.maestro("subtitle_hub_track_${track.id}"))
                    }
                }
            }
            Text(
                viewModel.savedSubtitle?.let { stringResource(R.string.subtitle_hub_saved, it) } ?: stringResource(R.string.subtitle_hub_none_saved),
                color = VlcMuted, style = MaterialTheme.typography.bodyMedium,
            )
            if (viewModel.features.subtitles) {
                OutlinedButton(onClick = { viewModel.subtitleFlowOpen = true }, enabled = token != null,
                    modifier = Modifier.fillMaxWidth().maestro(MaestroIds.DETAIL_FIND_SUBTITLES)) {
                    Text(if (viewModel.savedSubtitle != null) stringResource(R.string.subtitle_hub_find_another) else ui.getString(R.string.ui_find_subtitles_8a4dbc))
                }
                LocalSubtitleAttachmentButton(viewModel, item, enabled = token != null)
            }
            if (viewModel.savedSubtitle != null) TextButton(onClick = { viewModel.removeSavedSubtitle(item) }, modifier = Modifier.fillMaxWidth()) {
                Text(ui.getString(R.string.ui_remove_saved_subtitle_4ed88f))
            }
        }

        SectionCard(stringResource(R.string.subtitle_hub_timing)) {
            val target = timingTarget(playingHere, tvSubtitle, saved)
            when {
                !loaded -> Text(ui.getString(R.string.ui_opening_the_subtitle_2629bd), color = VlcMuted)
                target == null && playingHere && tvSubtitle?.kind == "off" -> Text(stringResource(R.string.subtitle_hub_timing_off), color = VlcMuted)
                target == null -> Text(stringResource(R.string.subtitle_hub_timing_nothing), color = VlcMuted)
                else -> key(target, loadedReload) {
                    val start = when (target) {
                        is TimingTarget.Saved -> Math.round((saved?.offset ?: 0.0) * 1000)
                        is TimingTarget.Embedded -> embeddedTimings[target.key] ?: 0L
                    }
                    // LG and Samsung take no remote commands (they report no track list): they follow the saved timing instead.
                    val takesCommands = tvTracks != null || tvSubtitle == null
                    QuickTiming(viewModel, item, target, start, live = playingHere && takesCommands, followsSave = playingHere) { savedMs ->
                        if (target is TimingTarget.Embedded) embeddedTimings = embeddedTimings + (target.key to savedMs)
                        else saved = saved?.copy(offset = savedMs / 1000.0)
                    }
                }
            }
            if (target is TimingTarget.Saved) {
                SavedSubtitleTimingButton(viewModel, item, enabled = token != null, label = stringResource(R.string.subtitle_hub_preview), onClosed = { reload++ })
            }
            if (!playingHere) Text(stringResource(R.string.subtitle_hub_timing_embedded_hint), color = VlcMuted, style = MaterialTheme.typography.bodySmall)
        }

        SectionCard(stringResource(R.string.subtitle_hub_look)) {
            LaunchedEffect(Unit) { if (viewModel.profiles.isEmpty()) viewModel.loadProfiles() }
            SubtitlePreview(SubtitleStyle.from(viewModel.profiles.firstOrNull()?.subtitleStyle))
            if (tvSubtitle?.kind == "embedded" && !tvSubtitle.text) Text(stringResource(R.string.subtitle_hub_picture_look), color = VlcMuted, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { styling = true }, modifier = Modifier.fillMaxWidth().maestro("subtitles_style")) {
                Text(stringResource(R.string.subtitle_hub_change_look))
            }
        }
        // Room for the "playing on TV" bar that floats over the bottom of the screen.
        Spacer(Modifier.height(88.dp))
    }
    if (styling) SubtitleStyleDialog(viewModel, null) { styling = false }
}

@Composable
private fun tvLabel(subtitle: TvSubtitle): String = when (subtitle.kind) {
    "off" -> stringResource(R.string.subtitle_hub_off)
    "embedded" -> {
        val name = subtitle.label?.takeIf(String::isNotBlank) ?: subtitle.language ?: stringResource(R.string.subtitle_hub_in_file)
        if (subtitle.text) name else stringResource(R.string.subtitle_hub_picture_track, name)
    }
    else -> subtitle.label?.takeIf(String::isNotBlank) ?: stringResource(R.string.subtitle_hub_saved_short)
}

/**
 * The quick timing buttons. Each tap moves the timing; while the title plays on a TV it changes there at once (as a
 * shift from what that TV loaded), and a moment after the last tap it is saved, so it sticks and every TV uses it.
 */
@Composable
private fun QuickTiming(viewModel: PhoneViewModel, item: LibraryItem, target: TimingTarget, startMs: Long, live: Boolean, followsSave: Boolean, onSaved: (Long) -> Unit) {
    val ui = androidx.compose.ui.platform.LocalContext.current.resources
    var offsetMs by remember { mutableStateOf(startMs) }
    // What the TV loaded: a live tap is sent as the difference from it. A save makes the TV reload, so it moves with it.
    var tvBaseMs by remember { mutableStateOf(startMs) }
    var savedMs by remember { mutableStateOf(startMs) }
    var note by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    fun move(to: Long) {
        offsetMs = to
        note = null
        if (live) viewModel.nudgeSubtitleOnTv(offsetMs - tvBaseMs)
    }
    LaunchedEffect(offsetMs) {
        if (offsetMs == savedMs) return@LaunchedEffect
        delay(TIMING_SAVE_DELAY_MS)
        val t = viewModel.accountTokenOrNull() ?: return@LaunchedEffect
        val value = offsetMs
        saving = true
        // A tap during the save cancels it (a newer value follows): that is no failure to report.
        val ok = try {
            when (target) {
                is TimingTarget.Saved -> viewModel.subtitleRequest("${target.id}/sync", t, "PATCH",
                    buildJsonObject { put("offset", value / 1000.0); put("scale", target.scale) }.toString())
                is TimingTarget.Embedded -> viewModel.subtitleRequest("embedded-timing/item/${item.id}", t, "PUT",
                    buildJsonObject { put("track", target.key); put("offset_ms", value) }.toString())
            }
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            saving = false
            throw e
        } catch (_: Exception) { false }
        saving = false
        if (ok) {
            savedMs = value
            onSaved(value)
            if (live) {
                // The TV reloads with the saved timing and drops its live shift; a tap made meanwhile is sent again.
                viewModel.notifyTvSubtitlesChanged(item)
                tvBaseMs = value
                if (offsetMs != value) viewModel.nudgeSubtitleOnTv(offsetMs - tvBaseMs)
            }
            note = ui.getString(R.string.subtitle_hub_timing_saved)
        } else note = ui.getString(R.string.subtitle_hub_timing_save_failed)
    }

    Surface(color = Color.Black, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Text(
            formatSyncOffset(offsetMs / 1000.0), Modifier.padding(vertical = 12.dp).maestro("subtitle_hub_offset"),
            color = Color.White, style = MaterialTheme.typography.headlineSmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        QUICK_TIMING_STEPS.forEach { step ->
            OutlinedButton(
                onClick = { move(nextTimingMs(offsetMs, step)) }, contentPadding = PaddingValues(horizontal = 4.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).maestro("subtitle_hub_step_$step"),
            ) { Text(stepLabel(step), maxLines = 1) }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            when {
                saving -> ui.getString(R.string.ui_saving_23e392)
                note != null -> note!!
                // Android TV draws subtitles from the file with VLC, which has already timed the next line.
                live && target is TimingTarget.Embedded -> stringResource(R.string.subtitle_hub_timing_next_line, viewModel.nowPlayingTvName)
                live -> stringResource(R.string.subtitle_hub_timing_live, viewModel.nowPlayingTvName)
                followsSave -> stringResource(R.string.subtitle_hub_timing_soon, viewModel.nowPlayingTvName)
                else -> stringResource(R.string.subtitle_hub_timing_every_tv)
            },
            color = VlcMuted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
        )
        if (offsetMs != 0L) TextButton(onClick = { move(0L) }, modifier = Modifier.maestro("subtitle_hub_timing_reset")) { Text(stringResource(R.string.subtitle_hub_reset)) }
    }
    Text(stringResource(R.string.subtitle_hub_timing_direction), color = VlcMuted, style = MaterialTheme.typography.bodySmall)
}

private fun stepLabel(step: Long): String = when {
    step % 1000L == 0L -> "%+d s".format(step / 1000)
    else -> "%+.2f".format(java.util.Locale.US, step / 1000.0)
}.replace('-', '−')
