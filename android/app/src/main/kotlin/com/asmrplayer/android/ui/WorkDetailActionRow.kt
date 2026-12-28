package com.asmrplayer.android.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun WorkDetailActionRow(
    resume: TrackProgress?, playing: Boolean, collected: Boolean, liked: Boolean,
    playEnabled: Boolean, actionsEnabled: Boolean,
    onPlay: () -> Unit, onCollect: () -> Unit, onLike: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val narrow = maxWidth <= 335.dp
        val side = if (narrow) 52.dp else 64.dp
        val gap = if (narrow) 6.dp else 10.dp
        // Android scales label and headline sizes differently. Reserve three label-size glyphs.
        val sideWidth = maxOf(side, with(density) { 12.sp.toDp() * 3 + 6.dp }).coerceAtMost(maxWidth * .25f)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(gap)) {
            ListenButton(resume, playing, playEnabled, narrow, Modifier.weight(1f), onPlay)
            WorkToggle(Glyph.Collection, "收藏", collected, actionsEnabled, Modifier.width(sideWidth),
                if (collected) "已收藏，点击取消收藏，保留文件和收听记录" else "收藏，加入音频库", onCollect)
            WorkToggle(Glyph.Heart, "喜欢", liked, actionsEnabled, Modifier.width(sideWidth),
                if (liked) "已喜欢，取消作品喜欢" else "喜欢作品", onLike)
        }
    }
}

@Composable
private fun ListenButton(resume: TrackProgress?, playing: Boolean, enabled: Boolean,
    narrow: Boolean, modifier: Modifier, play: () -> Unit) {
    val reading = resume?.reading()
    val elapsed = reading?.elapsed
    val label = when {
        playing -> "暂停播放"
        elapsed != null -> "继续收听"
        else -> "播放当前目录"
    }
    val colors = MaterialTheme.colorScheme
    val motion = LocalUiMotion.current
    val progress = animateFloatAsState(reading?.fraction ?: 0f,
        if (motion) tween(280, easing = MotionEase) else snap(), label = "work resume progress")
    val labelStyle = MaterialTheme.typography.titleMedium.copy(fontSize = if (narrow) 15.sp else 16.sp,
        fontWeight = FontWeight.Bold)
    val timeStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp)
    val measure = rememberTextMeasurer()
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale = animateFloatAsState(if (pressed) .975f else 1f,
        if (motion) tween(if (pressed) 70 else 150, easing = MotionEase) else snap(), label = "work listen press")
    val ink = if (enabled) colors.onPrimary else colors.onSurfaceVariant
    BoxWithConstraints(modifier.graphicsLayer { scaleX = scale.value; scaleY = scale.value }
        .clip(RoundedCornerShape(16.dp))
        .background(motionColor(if (enabled) colors.primary else colors.surfaceContainerHigh))
        .clickable(source, ripple(color = ink), enabled, role = Role.Button, onClick = play)
        .drawWithContent {
            drawContent()
            val bar = 3.dp.toPx()
            drawRect(ink.copy(alpha = .55f), Offset(0f, size.height - bar), Size(size.width * progress.value, bar))
        }.heightIn(min = 52.dp).padding(horizontal = if (narrow) 10.dp else 16.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center) {
        val textPx = measure.measure(label, labelStyle, softWrap = false).size.width
        val timePx = elapsed?.let { measure.measure(it, timeStyle, softWrap = false).size.width } ?: 0
        val inline = elapsed != null && textPx + timePx + with(LocalDensity.current) { 40.dp.roundToPx() } <= constraints.maxWidth
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(if (inline) Modifier.weight(1f) else Modifier, horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically) {
                AppGlyph(if (playing) Glyph.Pause else Glyph.Play, Modifier.size(20.dp), ink, filled = true)
                Spacer(Modifier.width(if (narrow) 4.dp else 8.dp))
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(label, style = labelStyle, color = ink, textAlign = TextAlign.Center)
                    if (!inline && elapsed != null) Text(elapsed, style = timeStyle, color = ink)
                }
            }
            if (inline) Text(elapsed, Modifier.padding(start = 10.dp), style = timeStyle, color = ink)
        }
    }
}

@Composable
private fun WorkToggle(icon: Glyph, label: String, checked: Boolean, enabled: Boolean, modifier: Modifier,
    description: String, click: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    val tint = motionColor(if (checked) colors.primary else colors.onSurfaceVariant).copy(alpha = if (enabled) 1f else .5f)
    Column(modifier.clip(RoundedCornerShape(12.dp)).pressMotion(source, .91f)
        .toggleable(checked, source, ripple(), enabled, Role.Checkbox) { click() }
        .semantics { contentDescription = description }.heightIn(min = 52.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
        AppGlyph(icon, Modifier.size(21.dp), tint, filled = checked)
        Text(if (checked) "已$label" else label, color = tint, style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center)
    }
}
