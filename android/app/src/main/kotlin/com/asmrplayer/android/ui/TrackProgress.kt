package com.asmrplayer.android.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.asmrplayer.android.PlayerScreenState
import com.asmrplayer.android.data.VersionCollectionEntry
import kotlinx.coroutines.flow.StateFlow

internal data class TrackProgress(
    val position: Long, val duration: Long, val completed: Boolean,
    val live: StateFlow<Long>? = null,
) {
    fun at(livePosition: Long?): TrackReading {
        val elapsed = (livePosition ?: position).coerceIn(0, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val done = livePosition == null && completed
        val started = !done && (livePosition != null || elapsed > 0)
        return TrackReading(
            elapsed = if (started) progressClock(elapsed) else null,
            total = if (duration > 0) progressClock(duration) else null,
            done = done,
            fraction = if (started && duration > 0) elapsed.toFloat() / duration else null,
        )
    }
}

internal data class TrackReading(val elapsed: String?, val total: String?, val done: Boolean, val fraction: Float?) {
    val description: String get() = listOfNotNull(
        when {
            done -> "已听完"
            elapsed != null -> "听到 $elapsed"
            else -> null
        },
        total?.let { "时长 $it" } ?: "时长未知",
    ).joinToString("，")
}

internal fun progressClock(ms: Long): String {
    val seconds = ms / 1000
    val hours = seconds / 3600
    val prefix = if (hours > 0) "$hours:" else ""
    return prefix + (seconds / 60 % 60).toString().padStart(2, '0') + ":" + (seconds % 60).toString().padStart(2, '0')
}

// Only the active row subscribes to the player clock. Queue identity is by occurrence,
// while the stored resume point belongs to the exact version across all three lists.
internal fun PlayerScreenState.trackProgress(
    current: Boolean, clock: StateFlow<Long>, length: Long?, saved: VersionCollectionEntry?,
) = trackProgress(current, clock, length, saved?.positionMs, saved?.durationMs, saved?.completed == true)

internal fun PlayerScreenState.trackProgress(
    current: Boolean, clock: StateFlow<Long>, length: Long?,
    savedPosition: Long?, savedDuration: Long?, completed: Boolean,
): TrackProgress {
    val active = current && connected && !ended
    return TrackProgress(
        savedPosition ?: 0L,
        duration.takeIf { current && it > 0 } ?: length?.takeIf { it > 0 } ?: savedDuration ?: 0L,
        completed || (current && ended),
        if (active) clock else null,
    )
}

@Composable
internal fun TrackProgress.reading(): TrackReading {
    val clock = live
    val position = if (clock != null) {
        val millis by clock.collectAsStateWithLifecycle()
        millis
    } else null
    return remember(this, position?.div(1000)) { at(position) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrackProgressLine(progress: TrackProgress, detail: Boolean = false, narrow: Boolean = false,
    current: Boolean = progress.live != null) {
    val reading = progress.reading()
    val colors = MaterialTheme.colorScheme
    val muted = colors.onSurfaceVariant
    val ink = if (current) colors.primary else colors.onSurface
    val green = if (colors.surface.luminance() > .5f) Color(0xFF15745C) else Color(0xFF34D399)
    val style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = if (detail) 18.sp else 20.sp, fontFeatureSettings = "tnum")
    val prefixWidth = with(LocalDensity.current) {
        if (detail) 12.sp.toDp() * 5 - (if (narrow) 4.dp else 0.dp) else 56.sp.toDp()
    }
    val checkSize = with(LocalDensity.current) { 14.sp.toDp() }
    val total = reading.total
    val elapsed = reading.elapsed
    FlowRow(
        Modifier.fillMaxWidth().clearAndSetSemantics {
            contentDescription = if (detail && !reading.done && elapsed == null) "未收听，${reading.description}" else reading.description
        },
        horizontalArrangement = Arrangement.spacedBy(if (detail && !narrow) 8.dp else 6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        // The check and the elapsed time share one slot, so the total always starts at the same point.
        if (reading.done) {
            Row(Modifier.widthIn(min = prefixWidth).align(Alignment.CenterVertically),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                AppGlyph(Glyph.Check, Modifier.size(checkSize).border(1.dp, green, CircleShape).padding(2.dp), green)
                Text("已听完", style = style.copy(fontSize = 12.sp), color = green)
            }
        } else if (elapsed != null) {
            Row(Modifier.widthIn(min = prefixWidth).align(Alignment.CenterVertically),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (detail && total != null) Arrangement.SpaceBetween else Arrangement.spacedBy(6.dp)) {
                if (total == null) Text("听到", style = style, color = muted)
                Text(elapsed, style = style, color = ink, fontWeight = FontWeight.SemiBold)
                if (total != null) Text("/", Modifier.padding(start = if (detail) 4.dp else 0.dp), style = style, color = muted)
            }
        } else if (detail) {
            Text("未收听", Modifier.widthIn(min = prefixWidth).align(Alignment.CenterVertically), style = style, color = muted)
        }
        if (total != null || (!reading.done && elapsed == null)) {
            Text(total ?: "—", style = style, color = muted, modifier = Modifier.align(Alignment.CenterVertically))
        }
        reading.fraction?.let { fraction ->
            val fill = if (detail && LocalUiMotion.current) animateFloatAsState(fraction, tween(320),
                label = "track progress") else null
            Box(Modifier.align(Alignment.CenterVertically).padding(start = if (detail) 0.dp else 4.dp)
                .width(if (narrow) 40.dp else if (detail) 60.dp else 72.dp).height(3.dp)
                .background(if (detail) colors.primary.copy(alpha = .18f) else muted.copy(alpha = .24f), CircleShape)
                .drawBehind {
                    drawRoundRect(colors.primary, size = Size(size.width * (fill?.value ?: fraction), size.height),
                        cornerRadius = CornerRadius(size.height / 2))
                })
        }
    }
}
