package com.asmrplayer.android.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.asmrplayer.android.LibraryToolsState
import com.asmrplayer.android.subtitles.FloatingSubtitleSettings

@Composable
internal fun FloatingSubtitleToggle(settings: FloatingSubtitleSettings, hidden: Boolean, data: LibraryToolsState) {
    val context = LocalContext.current
    val enabled by settings.enabled.collectAsStateWithLifecycle()
    val error by settings.error.collectAsStateWithLifecycle()
    val appName = remember(context) { context.applicationInfo.loadLabel(context.packageManager) }
    // The Settings activity does not return a permission result. Check the
    // actual grant on return, including when the user simply pressed Back.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        settings.setEnabled(true)
    }
    val hint = error ?: when {
        !enabled -> "切到其他应用时显示字幕。首次开启请在系统设置中允许「${appName}」显示在其他应用上层。"
        hidden -> "当前内容已隐藏，悬浮字幕也会隐藏。"
        data.subtitleError != null -> "字幕读取失败，请在「字幕与字号」中检查来源。"
        !data.subtitleBusy && data.subtitles?.original == null && data.subtitles?.translation == null ->
            "当前音轨没有可显示的字幕，可在「字幕与字号」中选择。"
        else -> "播放时切到其他应用即可看到字幕，拖动可调整位置，长按可关闭。"
    }
    ToggleRow("悬浮字幕", hint, enabled, true) { value ->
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
}
