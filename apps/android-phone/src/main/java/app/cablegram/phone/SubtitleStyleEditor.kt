package app.cablegram.phone

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Edits a profile's subtitle look on the TVs (#241). Every choice is saved at once and the TVs redraw, so the
 * person can watch the change on the TV while choosing; the preview shows it here too.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubtitleStyleDialog(viewModel: PhoneViewModel, startProfileId: String?, onDismiss: () -> Unit) {
    LaunchedEffect(Unit) { if (viewModel.profiles.isEmpty()) viewModel.loadProfiles() }
    val profiles = viewModel.profiles
    var profileId by remember { mutableStateOf(startProfileId) }
    val profile = profiles.firstOrNull { it.id == profileId } ?: profiles.firstOrNull()
    val style = SubtitleStyle.from(profile?.subtitleStyle)
    fun change(next: SubtitleStyle?) { profile?.let { viewModel.updateProfileSubtitleStyle(it, next) } }

    AlertDialog(
        modifier = Modifier.maestroRoot(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.subtitle_style_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (profile == null) {
                    Text(stringResource(R.string.subtitle_style_loading), color = VlcMuted)
                    return@Column
                }
                if (profiles.size > 1) {
                    Label(stringResource(R.string.subtitle_style_profile))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        profiles.forEach { p ->
                            FilterChip(selected = p.id == profile.id, onClick = { profileId = p.id }, label = { Text(p.name) },
                                modifier = Modifier.maestro("subtitle_style_profile_${p.id}"))
                        }
                    }
                }
                SubtitlePreview(style)
                Label(stringResource(R.string.subtitle_style_size))
                Choices(SubtitleStyle.Size.entries, style.size, { sizeName(it) }, "size") { change(style.copy(size = it)) }
                Label(stringResource(R.string.subtitle_style_color))
                Choices(SubtitleStyle.TextColor.entries, style.color, { colorName(it) }, "color") { change(style.copy(color = it)) }
                Label(stringResource(R.string.subtitle_style_background))
                Choices(SubtitleStyle.Background.entries, style.background, { backgroundName(it) }, "background") { change(style.copy(background = it)) }
                Label(stringResource(R.string.subtitle_style_edge))
                Choices(SubtitleStyle.Edge.entries, style.edge, { edgeName(it) }, "edge") { change(style.copy(edge = it)) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.subtitle_style_bold), Modifier.weight(1f))
                    Switch(
                        checked = style.bold, onCheckedChange = { change(style.copy(bold = it)) }, modifier = Modifier.maestro("subtitle_style_bold"),
                        // The dialog's panel is the default "off" track color, so off needs its own colors to be seen.
                        colors = SwitchDefaults.colors(uncheckedThumbColor = VlcMuted, uncheckedTrackColor = Color(0xFF15171C), uncheckedBorderColor = VlcMuted),
                    )
                }
                Text(stringResource(R.string.subtitle_style_note), color = VlcMuted, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.maestro("subtitle_style_done")) { Text(stringResource(R.string.subtitle_style_done)) } },
        dismissButton = {
            TextButton(onClick = { change(null) }, enabled = profile?.subtitleStyle != null && profile.subtitleStyle !is kotlinx.serialization.json.JsonNull,
                modifier = Modifier.maestro("subtitle_style_reset")) { Text(stringResource(R.string.subtitle_style_reset)) }
        },
    )
}

@Composable
private fun Label(text: String) = Text(text, style = MaterialTheme.typography.labelLarge, color = VlcMuted)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T : Enum<T>> Choices(all: List<T>, selected: T, name: @Composable (T) -> String, tag: String, onSelect: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        all.forEach { value ->
            FilterChip(selected = value == selected, onClick = { onSelect(value) }, label = { Text(name(value)) },
                modifier = Modifier.maestro("subtitle_style_${tag}_${value.name.lowercase()}"))
        }
    }
}

/** A frame of "film" with a sample line, drawn the way the TVs draw it (smaller, to fit the phone). */
@Composable
internal fun SubtitlePreview(style: SubtitleStyle) {
    Box(
        Modifier.fillMaxWidth().heightIn(min = 112.dp)
            .background(Brush.verticalGradient(listOf(Color(0xFF6B8FA8), Color(0xFF3B4A36))), RoundedCornerShape(12.dp))
            .padding(12.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val base = TextStyle(
            fontSize = when (style.size) {
                SubtitleStyle.Size.SMALL -> 13.sp; SubtitleStyle.Size.MEDIUM -> 16.sp
                SubtitleStyle.Size.LARGE -> 20.sp; SubtitleStyle.Size.X_LARGE -> 24.sp
            },
            fontWeight = if (style.bold) FontWeight.Bold else FontWeight.Medium,
            textAlign = TextAlign.Center,
            shadow = if (style.edge == SubtitleStyle.Edge.SHADOW) Shadow(Color(0xE6000000), Offset(2f, 2f), 3f) else null,
        )
        val box = when (style.background) {
            SubtitleStyle.Background.NONE -> Modifier
            SubtitleStyle.Background.TRANSLUCENT -> Modifier.background(Color(0x59000000), RoundedCornerShape(4.dp))
            SubtitleStyle.Background.SOLID -> Modifier.background(Color.Black, RoundedCornerShape(4.dp))
        }
        val sample = stringResource(R.string.subtitle_style_sample)
        Box(box.padding(horizontal = 6.dp, vertical = 2.dp), contentAlignment = Alignment.Center) {
            if (style.edge == SubtitleStyle.Edge.OUTLINE) {
                Text(sample, style = base.copy(color = Color.Black, drawStyle = Stroke(width = 4f, join = StrokeJoin.Round)))
            }
            Text(sample, style = base.copy(color = Color(0xFF000000L or style.color.rgb.toLong())))
        }
    }
}

@Composable
private fun sizeName(size: SubtitleStyle.Size) = stringResource(
    when (size) {
        SubtitleStyle.Size.SMALL -> R.string.subtitle_style_small
        SubtitleStyle.Size.MEDIUM -> R.string.subtitle_style_medium
        SubtitleStyle.Size.LARGE -> R.string.subtitle_style_large
        SubtitleStyle.Size.X_LARGE -> R.string.subtitle_style_x_large
    },
)

@Composable
private fun colorName(color: SubtitleStyle.TextColor) = stringResource(
    when (color) {
        SubtitleStyle.TextColor.WHITE -> R.string.subtitle_style_white
        SubtitleStyle.TextColor.YELLOW -> R.string.subtitle_style_yellow
        SubtitleStyle.TextColor.CYAN -> R.string.subtitle_style_cyan
        SubtitleStyle.TextColor.GREEN -> R.string.subtitle_style_green
    },
)

@Composable
private fun backgroundName(background: SubtitleStyle.Background) = stringResource(
    when (background) {
        SubtitleStyle.Background.NONE -> R.string.subtitle_style_none
        SubtitleStyle.Background.TRANSLUCENT -> R.string.subtitle_style_translucent
        SubtitleStyle.Background.SOLID -> R.string.subtitle_style_solid
    },
)

@Composable
private fun edgeName(edge: SubtitleStyle.Edge) = stringResource(
    when (edge) {
        SubtitleStyle.Edge.NONE -> R.string.subtitle_style_none
        SubtitleStyle.Edge.OUTLINE -> R.string.subtitle_style_outline
        SubtitleStyle.Edge.SHADOW -> R.string.subtitle_style_shadow
    },
)
