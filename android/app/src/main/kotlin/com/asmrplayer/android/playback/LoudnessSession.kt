package com.asmrplayer.android.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.asmrplayer.android.data.AndroidBackend
import com.asmrplayer.core.DspConfig
import com.asmrplayer.core.LoudnessMeasurement
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/** Service owns scans and effective per-version gain; preferences never contain a track's gain. */
@UnstableApi
internal class LoudnessSession(private val context: Context, private val player: ExoPlayer,
    private val config: AtomicReference<DspConfig>, private val gain: AtomicReference<Double>,
    private val stopsBeforeNext: (Long) -> Boolean = { false }) {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val mutex = Mutex()
    private var job: Job? = null
    private var preloadClock: Job? = null
    @Volatile private var generation = 0
    private var key: Pair<String?, Boolean>? = null
    private data class Reading(val value: LoudnessMeasurement, val streamKey: String? = null)
    private data class Pending(val id: String, val task: Deferred<Reading?>)
    private var pending: Pending? = null
    private var measured: Reading? = null
    private var status = "开启后自动分析当前音轨，在线音轨只预读开头。"
    @Volatile private var progress = -1
    private var busy = false
    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { refresh() }
        override fun onIsPlayingChanged(isPlaying: Boolean) { updateClock() }
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)) prefetch()
        }
    }
    init {
        player.addListener(listener); refresh(); updateClock()
    }
    private fun updateClock() {
        preloadClock?.cancel()
        if (!player.isPlaying) return
        preloadClock = scope.launch {
            while (isActive) {
                delay(500L)
                prefetch()
            }
        }
    }
    fun refresh() {
        val cfg = config.get()
        val next = player.currentMediaItem?.mediaId to (cfg.normalize && !cfg.bypass)
        if (key != next) { key = next; start(false) } else { applyGain(); prefetch() }
    }
    fun cancel() {
        generation++; job?.cancel(); clearPending()
        busy = false; progress = -1; status = "分析已取消，可重新分析。"
    }
    fun analyze() { start(true) }
    private fun applyGain() {
        val cfg = config.get()
        val reading = measured
        val db = when {
            !cfg.normalize || cfg.bypass || reading == null -> 0.0
            reading.streamKey != null -> reading.value.previewGainDb(cfg.targetLufs, cfg.maxBoostDb)
            else -> reading.value.gainDb(cfg.targetLufs, cfg.maxBoostDb)
        }
        gain.set(if (cfg.leveler) db.coerceIn(-3.0, 3.0) else db)
    }

    private fun clearPending() { pending?.task?.cancel(); pending = null }

    // Exactly one candidate. Follow Media3's actual shuffle/repeat order and
    // transfer ownership of an in-flight preview when that version starts.
    private fun prefetch() {
        val cfg = config.get()
        val duration = player.duration
        val remaining = duration - player.currentPosition
        val index = if (duration > 0 && remaining in 1L..minOf(30_000L, duration/2) &&
            player.repeatMode != Player.REPEAT_MODE_ONE && !player.pauseAtEndOfMediaItems && !stopsBeforeNext(remaining))
            player.nextMediaItemIndex else -1
        val id = if (index in 0 until player.mediaItemCount) player.getMediaItemAt(index).mediaId else null
        if (id != pending?.id) clearPending()
        if (!player.isPlaying || id == null || id == player.currentMediaItem?.mediaId || pending != null) return
        // Prioritize the current track on a slow connection.
        if (player.totalBufferedDuration < minOf(remaining, 5_000L) - 100L) return
        pending = Pending(id, scope.async(Dispatchers.IO) {
            try {
                val backend = AndroidBackend.get(context)
                val source = backend.library.resolveSource(id, deferOnline = true)
                val uri = Uri.parse(source.uri)
                if (uri.scheme != "asmr") return@async null
                val key = VersionDataSource.streamKey(backend, id, source.sourceId)
                withTimeoutOrNull(12_000) {
                    val factory = VersionDataSource.Factory(context, backend, preview = true)
                    LoudnessScanner(context).preload(uri, factory, cfg.normalize && !cfg.bypass)?.let { Reading(it, key) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null } // A failed estimate must not interrupt the current item.
        })
    }

    private suspend fun preview(backend: AndroidBackend, uri: Uri, key: String, report: (Int) -> Unit): Reading {
        return withTimeout(12_000) {
            val factory = VersionDataSource.Factory(context, backend, preview = true)
            Reading(LoudnessScanner(context).preview(uri, factory, report), key)
        }
    }

    private fun start(force: Boolean) {
        val token = ++generation; job?.cancel(); measured = null; gain.set(0.0); busy = false; progress = -1
        val id = player.currentMediaItem?.mediaId
        val candidate = pending?.takeIf { !force && it.id == id && config.get().normalize && !config.get().bypass }
        if (candidate == null) clearPending() else pending = null
        if (id == null) { status = "选择音轨后可分析响度。"; return }
        if (!force && (!config.get().normalize || config.get().bypass)) { status = "音轨响度统一已关闭。"; return }
        status = "正在分析音轨响度…"; busy = true
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { mutex.withLock {
                    val backend = AndroidBackend.get(context)
                    val source = backend.library.resolveSource(id, deferOnline = true)
                    val uri = Uri.parse(source.uri)
                    if (uri.scheme == "asmr") {
                        val key = VersionDataSource.streamKey(backend, id, source.sourceId)
                        val ready = candidate?.task?.await()
                        val reading = ready?.takeIf { it.streamKey == key }
                            ?: preview(backend, uri, key) { if (generation == token) progress = it }
                        check(VersionDataSource.streamKey(backend, id, source.sourceId) == key)
                        return@withLock reading
                    }
                    candidate?.task?.cancel()
                    check(uri.scheme in setOf("content", "file"))
                    val row = requireNotNull(backend.database.library().source(source.sourceId))
                    val stamp = if (uri.scheme == "file") File(requireNotNull(uri.path)).let { "${it.length()}:${it.lastModified()}" } else "${row.size}:${row.modifiedMs}"
                    val fingerprint = digest("1|$id|${row.id}|${row.uri}|$stamp")
                    val folder = File(context.cacheDir, "loudness").apply { mkdirs() }
                    val file = File(folder, digest(id)+".json")
                    val cached = if (!force) read(file, fingerprint) else null
                    Reading(cached ?: LoudnessScanner(context).scan(uri) { if (generation == token) progress = it }.also { m ->
                        currentCoroutineContext().ensureActive()
                        val json = JSONObject().put("fingerprint", fingerprint).put("lufs", m.lufs ?: JSONObject.NULL).put("peak", m.peak).put("frames", m.frames)
                        file.writeText(json.toString())
                    })
                } }
                if (generation != token) return@launch
                measured = result; applyGain()
                val lu = result.value.lufs
                status = when {
                    result.streamKey != null && (lu == null || lu < -40.0) -> "开头太短或太安静，保留原音量。"
                    result.streamKey != null -> String.format(Locale.ROOT, "开头估算 %.1f LUFS", lu)
                    lu == null || lu <= -50.0 -> "音轨过短或太安静，保留原音量。"
                    else -> String.format(Locale.ROOT, "整轨响度 %.1f LUFS", lu)
                }
            } catch (_: TimeoutCancellationException) {
                if (generation == token) status = "预读超时，保留原音量。可重新分析。"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == token) status = "响度分析未完成，保留原音量。可检查网络或音源后重试。"
            } finally {
                candidate?.task?.cancel()
                if (generation == token) { busy = false; progress = -1; prefetch() }
            }
        }
    }
    fun state() = Bundle().apply {
        putString("loudnessStatus", status); putBoolean("loudnessBusy", busy); putInt("loudnessProgress", progress)
        putDouble("normalizationGainDb", gain.get())
    }
    fun close() { player.removeListener(listener); generation++; clearPending(); scope.cancel(); gain.set(0.0) }
    private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun read(file: File, fingerprint: String): LoudnessMeasurement? = try {
        val o = JSONObject(file.readText())
        if (o.getString("fingerprint") != fingerprint) null else LoudnessMeasurement(
            if (o.isNull("lufs")) null else o.getDouble("lufs"), o.getDouble("peak"), o.getLong("frames")).takeIf {
            (it.lufs?.isFinite() != false) && it.peak.isFinite() && it.peak >= 0 && it.frames > 0
        }
    } catch (_: Exception) { null }
}
