package app.cablegram.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import app.cablegram.player.SubtitleStyle
import kotlinx.coroutines.delay

/**
 * Draws the Cablegram subtitle showing now in the profile's [SubtitleStyle] (#241); the player reports the text, this
 * reads it ten times a second. Raised above the controls while they show, as on the TV web app.
 */
@Composable
fun SubtitleOverlay(text: () -> String, style: SubtitleStyle, raised: Boolean, modifier: Modifier = Modifier) {
    var shown by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) {
            shown = text()
            delay(100)
        }
    }
    val bottom by animateDpAsState(if (raised) 240.dp else 44.dp, label = "subtitle-bottom")
    Box(modifier.fillMaxSize().padding(start = 80.dp, end = 80.dp, bottom = bottom), contentAlignment = Alignment.BottomCenter) {
        if (shown.isNotEmpty()) StyledSubtitle(shown, style)
    }
}

@Composable
fun StyledSubtitle(text: String, style: SubtitleStyle, modifier: Modifier = Modifier) {
    val fill = Color(0xFF000000L or style.color.rgb.toLong())
    val base = TextStyle(
        fontSize = when (style.size) {
            SubtitleStyle.Size.SMALL -> 20.sp
            SubtitleStyle.Size.MEDIUM -> 26.sp
            SubtitleStyle.Size.LARGE -> 33.sp
            SubtitleStyle.Size.X_LARGE -> 40.sp
        },
        lineHeight = when (style.size) {
            SubtitleStyle.Size.SMALL -> 26.sp
            SubtitleStyle.Size.MEDIUM -> 34.sp
            SubtitleStyle.Size.LARGE -> 43.sp
            SubtitleStyle.Size.X_LARGE -> 52.sp
        },
        fontWeight = if (style.bold) FontWeight.Bold else FontWeight.Medium,
        textAlign = TextAlign.Center,
        shadow = if (style.edge == SubtitleStyle.Edge.SHADOW) Shadow(Color(0xE6000000), Offset(3f, 3f), 4f) else null,
    )
    val box = when (style.background) {
        SubtitleStyle.Background.NONE -> Modifier
        SubtitleStyle.Background.TRANSLUCENT -> Modifier.background(Color(0x59000000), RoundedCornerShape(4.dp))
        SubtitleStyle.Background.SOLID -> Modifier.background(Color.Black, RoundedCornerShape(4.dp))
    }
    Box(modifier.then(box).padding(horizontal = 8.dp, vertical = 2.dp), contentAlignment = Alignment.Center) {
        // The outline is the same text stroked in black underneath the filled text.
        if (style.edge == SubtitleStyle.Edge.OUTLINE) {
            Text(text, style = base.copy(color = Color.Black, drawStyle = Stroke(width = 5f, join = StrokeJoin.Round)))
        }
        Text(text, style = base.copy(color = fill))
    }
}

/** The Player Settings row name for one subtitle-look field. */
fun subtitleStyleFieldName(field: SubtitleStyle.Field): Int = when (field) {
    SubtitleStyle.Field.SIZE -> app.cablegram.R.string.subtitle_style_size
    SubtitleStyle.Field.COLOR -> app.cablegram.R.string.subtitle_style_color
    SubtitleStyle.Field.BACKGROUND -> app.cablegram.R.string.subtitle_style_background
    SubtitleStyle.Field.EDGE -> app.cablegram.R.string.subtitle_style_edge
    SubtitleStyle.Field.BOLD -> app.cablegram.R.string.subtitle_style_bold
}

/** The name of a field's current value in [style]. */
fun subtitleStyleValueName(style: SubtitleStyle, field: SubtitleStyle.Field): Int = when (field) {
    SubtitleStyle.Field.SIZE -> when (style.size) {
        SubtitleStyle.Size.SMALL -> app.cablegram.R.string.subtitle_style_small
        SubtitleStyle.Size.MEDIUM -> app.cablegram.R.string.subtitle_style_medium
        SubtitleStyle.Size.LARGE -> app.cablegram.R.string.subtitle_style_large
        SubtitleStyle.Size.X_LARGE -> app.cablegram.R.string.subtitle_style_x_large
    }
    SubtitleStyle.Field.COLOR -> when (style.color) {
        SubtitleStyle.TextColor.WHITE -> app.cablegram.R.string.subtitle_style_white
        SubtitleStyle.TextColor.YELLOW -> app.cablegram.R.string.subtitle_style_yellow
        SubtitleStyle.TextColor.CYAN -> app.cablegram.R.string.subtitle_style_cyan
        SubtitleStyle.TextColor.GREEN -> app.cablegram.R.string.subtitle_style_green
    }
    SubtitleStyle.Field.BACKGROUND -> when (style.background) {
        SubtitleStyle.Background.NONE -> app.cablegram.R.string.subtitle_style_none
        SubtitleStyle.Background.TRANSLUCENT -> app.cablegram.R.string.subtitle_style_translucent
        SubtitleStyle.Background.SOLID -> app.cablegram.R.string.subtitle_style_solid
    }
    SubtitleStyle.Field.EDGE -> when (style.edge) {
        SubtitleStyle.Edge.NONE -> app.cablegram.R.string.subtitle_style_none
        SubtitleStyle.Edge.OUTLINE -> app.cablegram.R.string.subtitle_style_outline
        SubtitleStyle.Edge.SHADOW -> app.cablegram.R.string.subtitle_style_shadow
    }
    SubtitleStyle.Field.BOLD -> if (style.bold) app.cablegram.R.string.subtitle_style_on else app.cablegram.R.string.subtitle_style_off
}
