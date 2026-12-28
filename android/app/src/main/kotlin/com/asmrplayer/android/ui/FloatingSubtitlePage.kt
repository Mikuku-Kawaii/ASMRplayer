package com.asmrplayer.android.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.asmrplayer.android.LibraryToolsState
import com.asmrplayer.android.subtitles.FloatingPreferences
import com.asmrplayer.android.subtitles.FloatingSubtitleSettings
import kotlin.math.roundToInt

@Composable
internal fun FloatingSubtitlePage(settings: FloatingSubtitleSettings, hidden: Boolean, data: LibraryToolsState) {
    val context = LocalContext.current
    val style by settings.options.collectAsStateWithLifecycle()
    var granted by remember { mutableStateOf(settings.permitted()) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    LifecycleResumeEffect(settings) {
        granted = settings.permitted()
        onPauseOrDispose { }
    }
    LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PageSpace.padding,
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { FloatingPreview(style, false) { expanded = true } }
        item {
            PreferencePanel {
                FloatingSubtitleToggle(settings, hidden, data, settingsPage = true)
                PreferenceLine(inset = true)
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PreferenceSegments(listOf(false, true), style.always, { if (it) "一直显示" else "仅后台显示" }) {
                        settings.update(style.copy(always = it))
                    }
                    MaintenanceHint(if (style.always) "在播放器内和切到其他应用时都显示。" else "切到其他应用时显示，回到播放器后隐藏。")
                }
            }
        }
        item {
            PreferenceSection("样式与播放", "不影响台本字号") {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    SubtitleSizeControl("悬浮字号", style.sizeSp, 16, 1) { settings.update(style.copy(sizeSp = it)) }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ToggleRow("显示底色", "关闭后保留文字阴影。", style.background, true) {
                        settings.update(style.copy(background = it))
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    ToggleRow("暂停时保留", "暂停后继续显示当前句。", style.keepPaused, true) {
                        settings.update(style.copy(keepPaused = it))
                    }
                }
            }
        }
        item {
            PreferencePanel {
                PreferenceLink(Glyph.ShieldCheck, "悬浮窗权限", if (granted) "已允许" else "未授权") {
                    val action = Settings.ACTION_MANAGE_OVERLAY_PERMISSION
                    runCatching { context.startActivity(Intent(action, "package:${context.packageName}".toUri())) }
                        .recoverCatching { context.startActivity(Intent(action)) }
                        .onFailure { android.widget.Toast.makeText(context, "请在系统设置中管理悬浮窗权限", android.widget.Toast.LENGTH_SHORT).show() }
                }
            }
        }
        item { Row(Modifier.padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppGlyph(Glyph.Drag, Modifier.size(18.dp), MaterialTheme.colorScheme.onSurfaceVariant)
            MaintenanceHint("拖动调整位置，长按关闭。锁屏或内容隐藏时自动收起。")
        } }
    }
    if (expanded) Dialog({ expanded = false }) {
        DialogMotion()
        FloatingPreview(style, true) { expanded = false }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SubtitleSizeControl(title: String, value: Int, start: Int, step: Int, change: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text("$value sp", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        GlyphButton(Glyph.Minus, "减小$title", { change((value - step).coerceAtLeast(start)) }, value > start)
        Slider(value.toFloat(), { change(it.roundToInt()) }, modifier = Modifier.weight(1f).semantics { contentDescription = title },
            valueRange = start.toFloat()..32f, steps = (32 - start) / step - 1,
            interactionSource = remember { MutableInteractionSource() },
            thumb = { Spacer(Modifier.size(17.dp).background(MaterialTheme.colorScheme.primary, CircleShape)) },
            track = {
                Box(Modifier.fillMaxWidth().height(5.dp).clip(CircleShape).background(MaterialTheme.colorScheme.outlineVariant)) {
                    Spacer(Modifier.fillMaxHeight().fillMaxWidth((value - start).toFloat() / (32 - start))
                        .background(MaterialTheme.colorScheme.primary))
                }
            })
        GlyphButton(Glyph.Plus, "增大$title", { change((value + step).coerceAtMost(32)) }, value < 32)
    }
}

@Composable
private fun FloatingPreview(style: FloatingPreferences, expanded: Boolean, action: () -> Unit) {
    Box(Modifier.fillMaxWidth().clip(SettingsShape).background(Brush.verticalGradient(listOf(
        Color(0xFF243969), Color(0xFF558DC3), Color(0xFF9BCCDC), Color(0xFF276887))))
        .clickable(role = Role.Button, onClickLabel = if (expanded) "收起预览" else "放大预览", onClick = action)
        .heightIn(min = if (expanded) 390.dp else 164.dp)) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            drawCircle(Brush.radialGradient(listOf(Color(0xFFFFF7D6), Color.Transparent),
                Offset(.78f * w, .32f * h), .46f * h), h, Offset(.78f * w, .32f * h))
            drawCircle(Color(0xFFFFF6DE), h * .08f, Offset(.78f * w, .32f * h))
            repeat(3) { i ->
                val y = (.58f + i * .11f) * h
                drawPath(Path().apply {
                    moveTo(0f, y)
                    cubicTo(w * .34f, y - h * .34f, .49f * w, y + .48f * h, w, y - .08f * h)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }, Color(0xFF142C51).copy(alpha = .28f + i * .15f))
            }
        }
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("效果预览", Modifier.weight(1f), color = Color.White, style = MaterialTheme.typography.labelLarge)
            AppGlyph(if (expanded) Glyph.Close else Glyph.Expand, Modifier.size(18.dp), Color.White)
        }
        Box(Modifier.align(Alignment.Center).padding(start = 12.dp, end = 12.dp, top = 46.dp, bottom = 20.dp)
            .background(if (style.background) Color(0xD4151925) else Color.Transparent, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text("听，窗外的雨变小了。", color = Color(0xFFFCFAFF), textAlign = TextAlign.Center,
                style = TextStyle(fontSize = style.sizeSp.sp, lineHeight = (style.sizeSp * 1.35f).sp,
                    shadow = if (style.background) null else Shadow(Color.Black, Offset(0f, 2f), 9f)))
        }
    }
}
