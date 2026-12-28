package com.asmrplayer.android.ui

import android.app.NotificationManager
import android.content.Intent
import androidx.core.net.toUri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.PlayerScreenState
import com.asmrplayer.android.PlayerViewModel
import com.asmrplayer.android.playback.PlaybackService

@UnstableApi
@Composable
internal fun SystemMediaPage(state: PlayerScreenState, model: PlayerViewModel) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var notifications by remember { mutableStateOf(true) }
    var channel by remember { mutableStateOf<String?>(null) }
    fun refresh() {
        notifications = NotificationManagerCompat.from(context).areNotificationsEnabled()
        channel = if (Build.VERSION.SDK_INT >= 26) context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(PlaybackService.MEDIA_CHANNEL)?.let { if (it.importance == NotificationManager.IMPORTANCE_NONE) "已关闭" else "已开启" } else "由系统统一管理"
    }
    fun settings(intent: Intent) {
        try { context.startActivity(intent) }
        catch (_: android.content.ActivityNotFoundException) {
            try { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())) }
            catch (_: android.content.ActivityNotFoundException) { model.showError("无法打开设置，请从系统设置中找到 ASMR Player。") }
        }
    }
    DisposableEffect(owner, context) {
        refresh()
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PageSpace.padding, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            val mask = state.privateMetadata || hiddenCurrent(state)
            SettingsHero(Glyph.Lock, "系统媒体预览",
                if (mask || state.index !in state.queue.indices) "ASMR Player" else displayTitle(state),
                (if (state.playing) "正在播放" else if (state.index in state.queue.indices) "已暂停" else "暂无播放") +
                    (if (mask) " · 已隐藏标题与封面" else " · 显示作品信息")) {
                val position by model.positionMs.collectAsStateWithLifecycle()
                if (state.index in state.queue.indices) Row(Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    LinearProgressIndicator(progress = { (position.toFloat() / state.duration.coerceAtLeast(1)).coerceIn(0f, 1f) },
                        modifier = Modifier.weight(1f).height(6.dp), drawStopIndicator = {})
                    GlyphButton(if (state.playing) Glyph.Pause else Glyph.Play, if (state.playing) "暂停" else "播放",
                        model::togglePlayback, state.connected)
                }
            }
        }
        item { PreferencePanel {
            SettingsToggle("隐藏标题与封面", state.privateMetadata, "同时应用于通知、锁屏、桌面小组件和系统媒体卡片。",
                enabled = state.connected, change = model::setPrivacy)
        } }
        item { PreferenceSection("媒体通知", if (state.connected) "媒体会话已连接" else "媒体会话正在连接") {
            PreferenceLink(Glyph.Bell, "应用通知", if (notifications) "已开启" else "已关闭") {
                settings(if (Build.VERSION.SDK_INT >= 26) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
            }
            PreferenceLine(inset = true)
            PreferenceLink(Glyph.Music, "播放通知", channel ?: "首次播放后创建") {
                settings(if (Build.VERSION.SDK_INT >= 26 && channel != null) Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, PlaybackService.MEDIA_CHANNEL)
                    else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
            }
        } }
        item { PreferenceSection("桌面小组件") {
            SettingsRow(Glyph.Grid, "组件外观", detail = "在桌面查看音轨、播放和切歌。") {
                context.startActivity(Intent(context, com.asmrplayer.android.widget.WidgetConfigurationActivity::class.java))
            }
            SettingsPanelAction("添加到桌面", Glyph.Plus, ActionTone.Accent) {
                val manager=android.appwidget.AppWidgetManager.getInstance(context)
                if(Build.VERSION.SDK_INT>=26 && manager.isRequestPinAppWidgetSupported) {
                    manager.requestPinAppWidget(android.content.ComponentName(context,com.asmrplayer.android.widget.PlaybackWidget::class.java),null,null)
                } else model.tools.message("请长按手机桌面，在小组件列表中选择 ASMR Player。")
            }
        } }
        item { PreferenceSection("厂商胶囊与灵动岛") {
            var expanded by remember { mutableStateOf(false) }
            SettingsRow(Glyph.Smartphone, "本机兼容说明", if (expanded) "收起" else "",
                "支持范围由系统版本和机型决定。", arrow = !expanded) { expanded = !expanded }
            MotionReveal(expanded) {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val maker = Build.MANUFACTURER.lowercase()
                    MaintenanceHint(when {
                        maker.contains("oppo") || maker.contains("oneplus") ->
                            "可在 ColorOS 通知与控制中心的流体云中查看支持应用。未列出时请用系统媒体通知与锁屏控制。"
                        maker.contains("xiaomi") || maker.contains("redmi") ->
                            "HyperOS 当前提供标准媒体控制，超级岛专属卡片需厂商准入。"
                        maker.contains("samsung") -> "One UI 支持机型可在 Now bar 使用音乐控制，显示由系统决定。"
                        else -> "已提供标准通知与锁屏媒体控制。尚未接入厂商专属胶囊。"
                    })
                    MotionTextButton({ settings(Intent(Settings.ACTION_SETTINGS)) }) { Text("打开系统设置") }
                }
            }
        } }
    }
}
