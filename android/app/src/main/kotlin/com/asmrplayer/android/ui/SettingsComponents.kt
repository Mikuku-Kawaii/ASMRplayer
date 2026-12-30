package com.asmrplayer.android.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.sin

internal val LocalSettingsPage = staticCompositionLocalOf { false }
internal val SettingsShape = RoundedCornerShape(20.dp)

@Composable
internal fun PreferenceSection(title: String, note: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.padding(start = 10.dp, end = 10.dp, top = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp,
                color = MaterialTheme.colorScheme.primary)
            note?.let {
                Text(it, Modifier.widthIn(max = 192.dp), style = MaterialTheme.typography.bodySmall,
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End)
            }
        }
        PreferencePanel(content)
    }
}

@Composable
internal fun PreferencePanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = SettingsShape, color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface) {
        Column(Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
internal fun PreferenceLine(inset: Boolean = false) {
    HorizontalDivider(Modifier.padding(start = if (inset) 52.dp else 16.dp, end = 16.dp),
        thickness = .7.dp, color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun PreferenceLink(icon: Glyph, title: String, status: String, highlight: Boolean = false, go: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tint = if (highlight) colors.primary else colors.onSurfaceVariant
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = go).heightIn(min = 52.dp)
        .padding(start = 18.dp, end = 14.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        AppGlyph(icon, Modifier.size(20.dp), tint)
        Spacer(Modifier.width(14.dp))
        BoxWithConstraints(Modifier.weight(1f)) {
            val stack = maxWidth < 208.dp || LocalDensity.current.fontScale > 1.22f
            val label = @Composable { Text(title, style = MaterialTheme.typography.bodyLarge, fontSize = 15.sp, color = colors.onSurface) }
            val value = @Composable { Text(status, color = tint, style = MaterialTheme.typography.bodySmall,
                fontSize = 13.sp, maxLines = if (stack) 2 else 1, overflow = TextOverflow.Ellipsis) }
            if (stack) Column { label(); if (status.isNotEmpty()) value() }
            else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.weight(1f)) { label() }
                Box(Modifier.widthIn(max = this@BoxWithConstraints.maxWidth * .44f)) { value() }
            }
        }
        Spacer(Modifier.width(6.dp))
        AppGlyph(Glyph.ChevronRight, Modifier.size(16.dp), colors.onSurfaceVariant)
    }
}

@Composable
internal fun <T> PreferenceSegments(values: List<T>, selected: T, label: (T) -> String, enabled: Boolean = true, choose: (T) -> Unit) {
    val c = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)).background(c.background).padding(4.dp)
        .selectableGroup()) {
        val vertical = maxWidth.value / values.size < 82 * LocalDensity.current.fontScale
        val option = @Composable { value: T, modifier: Modifier ->
            val active = value == selected
            val fill = if (vertical) motionColor(if (active) c.primaryContainer else Color.Transparent) else Color.Transparent
            Box(modifier.clip(RoundedCornerShape(12.dp)).background(fill)
                .selectable(active, enabled = enabled, role = Role.RadioButton) { choose(value) }
                .heightIn(min = 48.dp).padding(4.dp), contentAlignment = Alignment.Center) {
                Text(label(value), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = motionColor(if (active) c.primary else c.onSurfaceVariant))
            }
        }
        if (vertical) Column { values.forEach { option(it, Modifier.fillMaxWidth()) } }
        else Row(Modifier.height(IntrinsicSize.Min).segmentIndicator(values.indexOf(selected), values.size)) {
            values.forEach { option(it, Modifier.weight(1f).fillMaxHeight()) }
        }
    }
}

// The enclosing row owns the touch target and switch semantics.
@Composable
internal fun PreferenceSwitch(checked: Boolean, enabled: Boolean) {
    val c = MaterialTheme.colorScheme
    val t by animateFloatAsState(if (checked) 1f else 0f,
        tween(if (LocalUiMotion.current) 150 else 0), label = "switch")
    Canvas(Modifier.size(48.dp, 28.dp)) {
        val alpha = if (enabled) 1f else .4f
        val r = size.height / 2
        drawRoundRect(lerp(c.surfaceContainerHigh, c.primary, t), cornerRadius = CornerRadius(r), alpha = alpha)
        drawRoundRect(c.outline, cornerRadius = CornerRadius(r), style = Stroke(1.3.dp.toPx()), alpha = (1 - t) * alpha)
        val x = r + (size.width - r * 2) * if (layoutDirection == LayoutDirection.Rtl) 1 - t else t
        drawCircle(lerp(c.onSurfaceVariant, c.onPrimary, t), (8 + t * 2).dp.toPx(), Offset(x, r), alpha)
    }
}

@Composable
internal fun SettingsHero(icon: Glyph, label: String, title: String, detail: String,
    titleInset: androidx.compose.ui.unit.Dp = 0.dp, largeTitle: Boolean = false,
    content: (@Composable ColumnScope.() -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(SettingsShape)
        .background(Brush.linearGradient(listOf(c.primaryContainer, c.surfaceContainerLow)))
        .padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppGlyph(icon, Modifier.size(19.dp), c.primary)
            Text(label, color = c.primary, style = MaterialTheme.typography.labelLarge)
        }
        Text(title, Modifier.padding(end = titleInset), style = MaterialTheme.typography.titleLarge, color = c.onSurface, fontWeight = FontWeight.Bold,
            fontSize = if (largeTitle) 32.sp else 21.sp, lineHeight = if (largeTitle) 39.sp else 29.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (detail.isNotBlank()) Text(detail, Modifier.padding(end = titleInset), style = MaterialTheme.typography.bodySmall, fontSize = 13.sp,
            lineHeight = 20.sp, color = c.onSurfaceVariant)
        if (content != null) Box(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        }
    }
}

@Composable
internal fun PreviewWave(modifier: Modifier, played: Float, tint: Color) {
    Canvas(modifier) {
        val count = (size.width / 5.dp.toPx()).toInt().coerceAtLeast(1)
        repeat(count) { i ->
            val x = (i + .5f) * size.width / count
            val h = size.height * (.08f + .36f * abs(sin(i * .34f) * sin(i * 1.17f)))
            drawLine(if (x < size.width * played) tint else tint.copy(alpha = .28f),
                Offset(x, center.y - h), Offset(x, center.y + h), 2.5.dp.toPx(), StrokeCap.Round)
        }
    }
}

@Composable
internal fun SettingsRow(
    icon: Glyph?, title: String, value: String = "", detail: String? = null,
    accent: Boolean = false, enabled: Boolean = true, arrow: Boolean = true, warning: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val c = MaterialTheme.colorScheme
    val tint = when { warning -> c.error; accent -> c.primary; else -> c.onSurfaceVariant }
    val click = if (onClick == null) Modifier else Modifier.clickable(enabled, role = Role.Button, onClick = onClick)
    Row(Modifier.fillMaxWidth().then(click).heightIn(min = if (detail == null) 60.dp else 70.dp)
        .padding(start = 18.dp, end = 16.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            AppGlyph(icon, Modifier.size(20.dp), tint)
            Spacer(Modifier.width(14.dp))
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            val stacked = maxWidth < 210.dp || LocalDensity.current.fontScale > 1.22f
            val label = @Composable {
                Text(title, style = MaterialTheme.typography.bodyLarge, fontSize = 16.sp, color = c.onSurface)
                if (!detail.isNullOrEmpty()) Text(detail, Modifier.padding(top = 3.dp), style = MaterialTheme.typography.bodySmall,
                    fontSize = 13.sp, lineHeight = 20.sp, color = c.onSurfaceVariant)
            }
            val status = @Composable {
                Text(value, color = tint, style = MaterialTheme.typography.bodySmall, fontSize = 13.sp,
                    maxLines = if (stacked) 3 else 2, overflow = TextOverflow.Ellipsis)
            }
            if (stacked || value.isEmpty()) Column { label(); if (value.isNotEmpty()) status() }
            else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) { label() }
                Box(Modifier.widthIn(max = this@BoxWithConstraints.maxWidth * .48f)) { status() }
            }
        }
        if (trailing != null) trailing()
        else if (onClick != null && arrow) {
            Spacer(Modifier.width(6.dp))
            AppGlyph(Glyph.ChevronRight, Modifier.size(16.dp), c.onSurfaceVariant)
        }
    }
}

@Composable
internal fun SettingsToggle(
    title: String, checked: Boolean, detail: String? = null, icon: Glyph? = null,
    enabled: Boolean = true, change: (Boolean) -> Unit,
) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change)
        .heightIn(min = if (detail == null) 60.dp else 70.dp).padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically) {
        icon?.let {
            AppGlyph(it, Modifier.size(20.dp), c.onSurfaceVariant)
            Spacer(Modifier.width(16.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontSize = 16.sp, color = c.onSurface)
            detail?.let { Text(it, Modifier.padding(top = 3.dp), style = MaterialTheme.typography.bodySmall,
                fontSize = 13.sp, lineHeight = 20.sp, color = c.onSurfaceVariant) }
        }
        Spacer(Modifier.width(14.dp))
        PreferenceSwitch(checked, enabled)
    }
}

internal enum class ActionTone { Primary, Accent, Neutral, Danger }

@Composable
internal fun SettingsAction(
    title: String, modifier: Modifier = Modifier, icon: Glyph? = null, tone: ActionTone = ActionTone.Primary,
    enabled: Boolean = true, click: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val (fill, ink) = when (tone) {
        ActionTone.Primary -> c.primary to c.onPrimary
        ActionTone.Accent -> c.primaryContainer to c.primary
        ActionTone.Neutral -> c.surfaceContainerHigh to c.onSurface
        ActionTone.Danger -> c.error to c.onError
    }
    Button(click, modifier.fillMaxWidth().heightIn(min = 48.dp).pressMotion(interaction), enabled = enabled,
        shape = RoundedCornerShape(15.dp), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
        colors = ButtonDefaults.buttonColors(containerColor = fill, contentColor = ink), interactionSource = interaction) {
        icon?.let {
            AppGlyph(it, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(title, textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.bodyLarge, lineHeight = 21.sp)
    }
}

@Composable
internal fun SettingsPanelAction(title: String, icon: Glyph, tone: ActionTone, enabled: Boolean = true, click: () -> Unit) {
    Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        SettingsAction(title, icon = icon, tone = tone, enabled = enabled, click = click)
    }
}

@Composable
internal fun SettingsActions(content: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 272.dp || LocalDensity.current.fontScale > 1.2f) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { content(Modifier) }
        } else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { content(Modifier.weight(1f)) }
    }
}

@Composable
internal fun SettingsNote(text: String, icon: Glyph? = Glyph.Info, error: Boolean = false, panel: Boolean = false) {
    val c = MaterialTheme.colorScheme
    val bg = if (error) c.error.copy(alpha = .09f) else if (panel) c.surfaceContainerLow else Color.Transparent
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(bg)
        .padding(horizontal = if (panel || error) 14.dp else 10.dp, vertical = if (panel || error) 14.dp else 0.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        icon?.let { AppGlyph(it, Modifier.padding(top = 2.dp).size(16.dp), if (error) c.error else c.onSurfaceVariant) }
        Text(text, color = if (error) c.onSurface else c.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
            fontSize = 13.sp, lineHeight = 20.sp)
    }
}

@Composable
internal fun SettingsConfirm(icon: Glyph, title: String, detail: String, confirm: String,
    cancel: () -> Unit, enabled: Boolean = true, tone: ActionTone = ActionTone.Primary, accept: () -> Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest = cancel) {
        DialogMotion()
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface) {
            Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AppGlyph(icon, Modifier.size(23.dp), MaterialTheme.colorScheme.primary)
                Text(title, style = MaterialTheme.typography.headlineSmall)
                Text(detail, Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodyMedium, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SettingsActions { mod ->
                    SettingsAction("取消", tone = ActionTone.Neutral, modifier = mod, click = cancel)
                    SettingsAction(confirm, modifier = mod, enabled = enabled, tone = tone, click = accept)
                }
            }
        }
    }
}
