package com.asmrplayer.android.subtitles

import android.content.Context
import android.provider.Settings
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class FloatingPreferences(
    val always: Boolean = false,
    val background: Boolean = true,
    val keepPaused: Boolean = false,
    val sizeSp: Int = 22,
) {
    fun visible(enabled: Boolean, foreground: Boolean, unlocked: Boolean, playing: Boolean, paused: Boolean) =
        enabled && unlocked && (always || !foreground) && (playing || (keepPaused && paused))
}

internal class FloatingSubtitleSettings(private val app: Context) {
    private val prefs = app.getSharedPreferences("listening-ui", Context.MODE_PRIVATE)
    private val active = MutableStateFlow(prefs.getBoolean(ENABLED, false) && permitted())
    val enabled = active.asStateFlow()
    private val visible = MutableStateFlow(false)
    val foreground = visible.asStateFlow()
    private val problem = MutableStateFlow<String?>(null)
    val error = problem.asStateFlow()

    fun permitted() = Settings.canDrawOverlays(app)

    fun setForeground(value: Boolean) {
        visible.value = value
        if (value && active.value && !permitted()) setEnabled(false, "悬浮窗权限已关闭，请重新授权。")
    }

    fun setEnabled(value: Boolean, failure: String? = null) {
        val allowed = value && permitted()
        problem.value = if (value && !allowed) "未获得悬浮窗权限，点击开关可重新授权。" else failure
        prefs.edit { putBoolean(ENABLED, allowed) }
        active.value = allowed
    }

    var scriptSize: Float
        get() = prefs.getFloat("text-size", 22f).coerceIn(18f, 32f)
        set(value) = prefs.edit { putFloat("text-size", value.coerceIn(18f, 32f)) }

    // Freeze the old shared size once, before either slider can change it.
    private val preferences = MutableStateFlow(FloatingPreferences(
        always = prefs.getBoolean("overlay-always", false),
        background = prefs.getBoolean("overlay-background", true),
        keepPaused = prefs.getBoolean("overlay-paused", false),
        sizeSp = prefs.getInt("overlay-size", scriptSize.toInt()).coerceIn(16, 32),
    ))
    val options = preferences.asStateFlow()
    init {
        if (!prefs.contains("overlay-size")) prefs.edit { putInt("overlay-size", preferences.value.sizeSp) }
    }

    fun update(value: FloatingPreferences) {
        val next = value.copy(sizeSp = value.sizeSp.coerceIn(16, 32))
        prefs.edit {
            putBoolean("overlay-always", next.always)
            putBoolean("overlay-background", next.background)
            putBoolean("overlay-paused", next.keepPaused)
            putInt("overlay-size", next.sizeSp)
        }
        preferences.value = next
    }

    val x get() = prefs.getFloat("overlay-x", .5f)
    val y get() = prefs.getFloat("overlay-y", .78f)
    fun savePosition(x: Float, y: Float) {
        prefs.edit { putFloat("overlay-x", x).putFloat("overlay-y", y) }
    }

    private companion object { const val ENABLED = "floating-subtitles" }
}
