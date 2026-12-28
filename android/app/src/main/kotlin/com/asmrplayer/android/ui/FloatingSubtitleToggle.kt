package com.asmrplayer.android.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.asmrplayer.android.LibraryToolsState
import com.asmrplayer.android.subtitles.FloatingSubtitleSettings

@Composable
internal fun FloatingSubtitleToggle(settings: FloatingSubtitleSettings, hidden: Boolean, data: LibraryToolsState,
    settingsPage: Boolean = false) {
    val context = LocalContext.current
    val enabled by settings.enabled.collectAsStateWithLifecycle()
    val options by settings.options.collectAsStateWithLifecycle()
    val error by settings.error.collectAsStateWithLifecycle()
    val appName = remember(context) { context.applicationInfo.loadLabel(context.packageManager) }
    // The Settings activity does not return a permission result. Check the
    // actual grant on return, including when the user simply pressed Back.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        settings.setEnabled(true)
    }
    val hint = error ?: when {
        !enabled -> "首次开启需在系统设置中允许「${appName}」显示在其他应用上层。"
        hidden -> "当前内容已隐藏，悬浮字幕也会隐藏。"
        data.subtitleError != null -> "字幕读取失败，请在「字幕与字号」中检查来源。"
        !data.subtitleBusy && data.subtitles?.original == null && data.subtitles?.translation == null ->
            "当前音轨没有可显示的字幕，可在「字幕与字号」中选择。"
        options.always -> "在播放器内和其他应用上显示。拖动调整位置，长按关闭。"
        else -> "切到其他应用后显示。拖动调整位置，长按关闭。"
    }
    fun change(value: Boolean) {
        if (!value || settings.permitted()) {
            settings.setEnabled(value)
        } else {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${context.packageName}".toUri())
            try {
                try { permission.launch(intent) }
                catch (_: ActivityNotFoundException) { permission.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) }
            } catch (_: RuntimeException) {
                settings.setEnabled(false, "请在系统设置中允许「${appName}」显示在其他应用上层，再打开此开关。")
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    if (settingsPage) {
        Row(Modifier.fillMaxWidth().toggleable(value = enabled, role = Role.Switch, onValueChange = ::change)
            .heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            AppGlyph(Glyph.FloatingCaptions, Modifier.size(20.dp), colors.onSurfaceVariant)
            Text("开启悬浮字幕", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            PreferenceSwitch(enabled, true)
        }
        error?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            color = colors.error, style = MaterialTheme.typography.bodySmall) }
        return
    }
    Surface(shape = RoundedCornerShape(16.dp), color = colors.primaryContainer, contentColor = colors.onPrimaryContainer) {
        Column(Modifier.fillMaxWidth().toggleable(value = enabled, role = Role.Switch, onValueChange = ::change)
            .padding(horizontal = 12.dp).padding(top = 8.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AppGlyph(Glyph.FloatingCaptions, Modifier.size(20.dp))
                Text("悬浮字幕", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Switch(checked = enabled, onCheckedChange = null)
            }
            Text(hint, Modifier.padding(start = 32.dp, top = 4.dp), style = MaterialTheme.typography.bodySmall,
                color = if (error == null) colors.onSurfaceVariant else colors.error)
        }
    }
}
