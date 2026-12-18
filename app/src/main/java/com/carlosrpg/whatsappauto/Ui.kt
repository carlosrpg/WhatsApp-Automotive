package com.carlosrpg.whatsappauto

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** QuickSettings' Night Glass colours, so the two read as one car. Nothing to touch is under 84 dp. */
object Ui {
    val Background = Color(0xFF0B0F14)
    val Surface = Color(0xFF151B23)
    val Raised = Color(0xFF1E2631)
    val Hairline = Color(0x1AFFFFFF)
    val Text = Color(0xFFEEF2F7)
    val Soft = Color(0xFFC6D0DC)
    val Muted = Color(0xFF9AA6B6)
    val Green = Color(0xFF3DDC97)
    val OnGreen = Color(0xFF04150D)
    val Red = Color(0xFFFF5A5F)
    val Amber = Color(0xFFFFB547)
    val Touch = 84.dp
}

/** 24×24 paths in a round 2 px stroke. */
object Icons {
    const val Mic = "M12 3a3 3 0 0 0-3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3zM5 11a7 7 0 0 0 14 0M12 18v3"
    const val Back = "M15 5l-7 7 7 7"
    const val Close = "M6 6l12 12M18 6L6 18"
    const val Send = "M4 12L20 4l-5 16-4-6zM11 14L20 4"
    const val Lock = "M7 11V8a5 5 0 0 1 10 0v3M6 11h12a1 1 0 0 1 1 1v8a1 1 0 0 1-1 1H6a1 1 0 0 1-1-1v-8a1 1 0 0 1 1-1zM12 15v2"
    const val Bluetooth = "M7 7l10 10-5 4V3l5 4L7 17"
    const val Plus = "M12 5v14M5 12h14"
    const val Trash = "M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13M10 11v5M14 11v5"
    const val Check = "M5 12.5l5 5L19 7"
    const val Offline = "M5 12.6a10 10 0 0 1 14 0M8.5 16.1a5 5 0 0 1 7 0M2 9a15 15 0 0 1 20 0M12 19.5h.01M3 3l18 18"
}

@Composable
fun Icon(path: String, tint: Color, size: Dp = 32.dp) {
    val parsed = remember(path) { PathParser().parsePathString(path).toPath() }
    Canvas(Modifier.size(size)) {
        val k = this.size.minDimension / 24f
        scale(k, k, Offset.Zero) { drawPath(parsed, tint, style = Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
    }
}

/** Text at [size], drawn a fifth larger: the sizes are a phone's, the screen is an arm away. */
@Composable
fun Label(text: String, size: TextUnit = 20.sp, color: Color = Ui.Text, weight: FontWeight = FontWeight.Normal, modifier: Modifier = Modifier, lines: Int = Int.MAX_VALUE, align: TextAlign? = null) =
    Text(text, modifier, color, fontSize = size * 1.2f, lineHeight = size * 1.6f, fontWeight = weight, maxLines = lines, overflow = TextOverflow.Ellipsis, textAlign = align)

/** A round icon button. */
@Composable
fun RoundButton(icon: String, description: String, tint: Color = Ui.Text, background: Color = Ui.Raised, onClick: () -> Unit) = Box(
    Modifier.size(Ui.Touch).clip(CircleShape).background(background).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = description },
    Alignment.Center,
) { Icon(icon, tint) }

/** The wide button of a screen: green when it is the thing to do. */
@Composable
fun BigButton(text: String, modifier: Modifier = Modifier, icon: String? = null, primary: Boolean = true, enabled: Boolean = true, pulse: Boolean = false, color: Color = Ui.Green, onClick: () -> Unit) {
    val breath by rememberInfiniteTransition(label = "pulse").animateFloat(0.55f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "pulse")
    val fill = if (primary) color else Ui.Raised
    val ink = if (!enabled) Ui.Muted else if (primary) Ui.OnGreen else Ui.Text
    Row(
        modifier.height(Ui.Touch).clip(RoundedCornerShape(42.dp)).background(if (!enabled) Ui.Surface else if (pulse) fill.copy(alpha = breath) else fill)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 28.dp),
        Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, ink, 30.dp)
        Label(text, 22.sp, ink, FontWeight.SemiBold, lines = 1)
    }
}

/** A row to choose or act on. */
@Composable
fun Tile(title: String, subtitle: String? = null, selected: Boolean = false, onClick: (() -> Unit)? = null, leading: @Composable () -> Unit = {}, trailing: @Composable RowScope.() -> Unit = {}) {
    val shape = RoundedCornerShape(24.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(if (selected) Ui.Green.copy(alpha = 0.14f) else Ui.Surface)
            .border(BorderStroke(if (selected) 2.dp else 1.dp, if (selected) Ui.Green else Ui.Hairline), shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).padding(horizontal = 20.dp, vertical = 16.dp),
        Arrangement.spacedBy(18.dp), Alignment.CenterVertically,
    ) {
        leading()
        Column(Modifier.weight(1f)) {
            Label(title, 23.sp, weight = FontWeight.SemiBold, lines = 1)
            if (subtitle != null) Label(subtitle, 18.sp, Ui.Muted, lines = 4)
        }
        trailing()
    }
}

private val FACES = listOf(Color(0xFF2BC88A), Color(0xFF4DA3FF), Color(0xFFFF7A2E), Color(0xFFB07CFF), Color(0xFFF2B84B), Color(0xFFFF6F91))

/** A person's [picture], or without one their initial on their own colour. */
@Composable
fun Face(name: String, size: Dp = 56.dp, picture: Bitmap? = null) {
    if (picture != null) return Image(picture.asImageBitmap(), null, Modifier.size(size).clip(CircleShape), contentScale = ContentScale.Crop)
    val color = FACES[(name.hashCode() and Int.MAX_VALUE) % FACES.size]
    Box(Modifier.size(size).clip(CircleShape).background(Brush.linearGradient(listOf(color, color.copy(alpha = 0.55f)))), Alignment.Center) {
        Label(name.trim().take(1).uppercase(), (size.value * 0.42f).sp, Color.White, FontWeight.Bold)
    }
}

/** An icon in a soft disc, over the title of a screen. */
@Composable
fun Emblem(icon: String, tint: Color = Ui.Green) =
    Box(Modifier.size(112.dp).clip(CircleShape).background(tint.copy(alpha = 0.14f)), Alignment.Center) { Icon(icon, tint, 56.dp) }

/** A screen of words and choices, centred and no wider than reads well. */
@Composable
fun Page(content: @Composable () -> Unit) = Box(Modifier.fillMaxSize().background(Ui.Background), Alignment.TopCenter) {
    Column(
        Modifier.widthIn(max = 860.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 32.dp, vertical = 40.dp),
        Arrangement.spacedBy(20.dp), Alignment.CenterHorizontally,
    ) { content() }
}
