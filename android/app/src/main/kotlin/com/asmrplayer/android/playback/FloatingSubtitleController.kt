package com.asmrplayer.android.playback

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import com.asmrplayer.android.data.AndroidBackend
import com.asmrplayer.android.subtitles.BilingualSubtitles
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Uses the service's player even after the Activity and its ViewModel are gone. */
internal class FloatingSubtitleController(
    private val context: Context,
    private val player: Player,
    private val backend: AndroidBackend,
) : Player.Listener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val settings = backend.floatingSubtitles
    private val window = FloatingSubtitleWindow(context, settings)
    private data class Playback(val version: String?, val playing: Boolean, val paused: Boolean)
    private val playback = MutableStateFlow(snapshot())
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val unlocked = MutableStateFlow(screenVisible())
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            unlocked.value = intent.action != Intent.ACTION_SCREEN_OFF && screenVisible()
        }
    }

    init {
        player.addListener(this)
        ContextCompat.registerReceiver(context, screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch {
            combine(settings.enabled, settings.foreground, playback, unlocked, settings.options) {
                    enabled, foreground, state, visible, options ->
                state.version.takeIf { options.visible(enabled, foreground, visible, state.playing, state.paused) }
            }.distinctUntilChanged().collectLatest { version ->
                if (version == null) return@collectLatest
                try {
                    if (!settings.permitted()) {
                        settings.setEnabled(false, "悬浮窗权限已关闭，请重新授权。")
                        return@collectLatest
                    }
                    observeTrack(version)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    settings.setEnabled(false, "悬浮字幕无法显示，请检查悬浮窗权限后重试。")
                } finally {
                    window.hide()
                }
            }
        }
    }

    private fun snapshot() = Playback(
        player.currentMediaItem?.mediaId, player.isPlaying,
        !player.playWhenReady && player.playbackState == Player.STATE_READY && player.playerError == null,
    )
    private fun screenVisible() = power.isInteractive && !keyguard.isKeyguardLocked

    override fun onEvents(player: Player, events: Player.Events) {
        playback.value = snapshot()
    }

    private suspend fun observeTrack(version: String) {
        val dao = backend.database.library()
        val work = dao.version(version)?.workId ?: return
        combine(dao.observeRating(work), backend.library.preferences) { rating, filter ->
            when (rating) {
                null -> false
                "NSFW" -> filter.includeNsfw
                "UNRATED" -> filter.includeUnrated
                else -> true
            }
        }.distinctUntilChanged().collectLatest { visible ->
            if (visible) {
                backend.playbackSubtitles.observe(version, work).map { it.subtitles }.distinctUntilChanged()
                    .collectLatest { subtitles ->
                        try {
                            if (subtitles != null && (subtitles.original != null || subtitles.translation != null)) {
                                render(version, subtitles)
                            }
                        } finally { window.hide() }
                    }
            }
        }
    }

    private suspend fun render(version: String, text: BilingualSubtitles) {
        // The outer collectLatest cancels this loop on mode, playback or visibility changes.
        while (currentCoroutineContext().isActive) {
            if (player.currentMediaItem?.mediaId != version) return
            if (!settings.permitted()) {
                settings.setEnabled(false, "悬浮窗权限已关闭，请重新授权。")
                return
            }
            val line = text.floatingLine(player.currentPosition)
            if (line.isBlank()) window.hide() else window.show(line)
            // Read the real media time again after seeks, speed changes and A–B jumps.
            delay(if (player.isPlaying) 120L else 400L)
        }
    }

    fun close() {
        player.removeListener(this)
        context.unregisterReceiver(screen)
        scope.cancel()
        window.hide()
    }
}

/** Follow the player excerpt: hold the primary sentence across gaps. A separate
 * translation only appears during its own interval, including its extra offset. */
internal fun BilingualSubtitles.floatingLine(position: Long): String {
    val (first, second) = active(position)
    val primary = if (original == null) {
        second.ifEmpty { translation?.display(position, preference.offsetMs + preference.translationOffsetMs).orEmpty() }
    } else {
        first.ifEmpty { original.display(position, preference.offsetMs) } + second
    }
    return primary.joinToString("\n") { it.text }
}
