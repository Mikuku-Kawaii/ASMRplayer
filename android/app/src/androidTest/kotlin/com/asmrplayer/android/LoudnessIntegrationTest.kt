package com.asmrplayer.android

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.*
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.asmrplayer.android.data.*
import com.asmrplayer.android.playback.*
import com.asmrplayer.android.online.OnlineFixtureServer
import com.asmrplayer.core.DspConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.*

@UnstableApi
@RunWith(AndroidJUnit4::class)
class LoudnessIntegrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun <T> main(block: () -> T): T {
        var result: T? = null; instrumentation.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST") return result as T
    }
    private fun wav(file: File, amplitude: Double, seconds: Int = 8) {
        val bytes = 48000*seconds*4
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(bytes+36).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(2).putInt(48000).putInt(192000).putShort(4).putShort(16).put("data".toByteArray()).putInt(bytes)
        file.outputStream().use { stream ->
            stream.write(header.array())
            val block = ByteBuffer.allocate(192000).order(ByteOrder.LITTLE_ENDIAN)
            repeat(48000) { val sample = (sin(2*PI*1000*it/48000)*amplitude*32767).roundToInt().toShort(); block.putShort(sample).putShort(sample) }
            repeat(seconds) { stream.write(block.array()) }
        }
    }
    @Test fun scannerDecodesWavAndMp3AndHonorsCancellation() = runBlocking {
        val wav = File(context.cacheDir, "loudness-synthetic.wav")
        val mp3 = File(context.cacheDir, "loudness-synthetic.mp3")
        try {
            wav(wav, 10.0.pow(-23.0/20))
            var progress = -1
            val result = LoudnessScanner(context).scan(Uri.fromFile(wav)) { progress = it }
            assertEquals(-23.0, result.lufs!!, 0.1); assertEquals(48000L*8, result.frames); assertTrue(progress > 50)
            instrumentation.context.assets.open("stereo_lr_check.mp3").use { input -> mp3.outputStream().use { input.copyTo(it) } }
            val compressed = LoudnessScanner(context).scan(Uri.fromFile(mp3)) {}
            assertTrue(compressed.frames > 48000); assertNotNull(compressed.lufs)
            val task = launch(Dispatchers.Default) {
                LoudnessScanner(context).scan(Uri.fromFile(wav)) { cancel() }
            }
            task.join(); assertTrue(task.isCancelled)
        } finally { wav.delete(); mp3.delete() }
    }
    @Test fun oldSettingsAndIndependentSwitchesSurviveHeadphoneProfiles() {
        val old = JSONObject(DspSettings.encode(DspConfig())).apply {
            remove("leveler"); remove("normalize"); remove("targetLufs"); remove("maxBoostDb")
        }
        assertEquals(DspConfig(), DspSettings.decode(old.toString()))
        val desired = DspConfig(leveler = true, normalize = true, targetLufs = -25.0, maxBoostDb = 3.0)
        assertEquals(desired, DspSettings.decode(DspSettings.encode(desired)))
        val prefs = context.getSharedPreferences("loudness-test-${System.nanoTime()}", Context.MODE_PRIVATE)
        try {
            var actual = DspConfig()
            val first = HeadphonePreferences(prefs, actual) { actual = it }
            first.edited(desired); first.save("Loudness"); val id = first.state.activeId
            val restored = HeadphonePreferences(prefs, actual) { actual = it }
            restored.select(id); assertEquals(desired, actual)
            restored.edited(desired.copy(leveler = false)); restored.save("Track only", id)
            assertTrue(restored.state.profiles.single().config.normalize)
            assertFalse(restored.state.profiles.single().config.leveler)
        } finally { prefs.edit().clear().commit() }
    }
    @Test fun onlinePreviewReadsSixSecondsThroughPlaybackCacheWithoutDownload() = runBlocking {
        check(context.packageName.endsWith(".uitest"))
        val backend = AndroidBackend.get(context)
        val previous = backend.online.account.state.value.apiBase
        val scanner = LoudnessScanner(context)
        val factory = VersionDataSource.Factory(context, backend, preview = true)
        OnlineFixtureServer(durationSeconds = 36).use { server ->
            try {
                server.mode = "ignore-range"
                backend.online.account.setApiBase(server.base)
                val id = backend.online.importWork("123456").versionIds.single()
                val uri = Uri.parse("asmr://version/$id")
                val before = CacheMetrics.networkBytes.get()
                val sample = scanner.preview(uri, factory) {}
                val after = CacheMetrics.networkBytes.get()
                assertEquals(6 * 48000L, sample.frames)
                assertNull(sample.lufs)
                assertTrue("bytes=${after-before}", after-before in 1L until server.bytes.size/2L)
                assertTrue(backend.database.library().sources(id).none { it.kind == "local_downloaded" })
                server.mode = "unauthorized"
                assertEquals(sample, scanner.preview(uri, factory) {})
                assertEquals(after, CacheMetrics.networkBytes.get())
            } finally { backend.online.account.setApiBase(previous) }
        }
    }
    @Test fun reorderedNextOnlineItemIsMeasuredBeforeTransitionAndOnlyAppliedToItsVersion() = runBlocking {
        check(context.packageName.endsWith(".uitest"))
        val backend = AndroidBackend.get(context)
        val previous = backend.online.account.state.value.apiBase
        val cfg = AtomicReference(DspConfig(normalize = true))
        val gain = AtomicReference(0.0)
        val clock = File(context.cacheDir, "level-clock.wav")
        val player = main { ExoPlayer.Builder(context).build().apply { volume = 0f } }
        val session = main { LoudnessSession(context, player, cfg, gain) }
        suspend fun until(condition: () -> Boolean) {
            withTimeout(15000) { while (!condition()) delay(50) }
        }
        OnlineFixtureServer(durationSeconds = 24).use { server ->
            try {
                server.nestedSecondTrack = true
                backend.online.account.setApiBase(server.base)
                val imported = backend.online.importWork("123456")
                val versions = backend.library.versions(imported.workId).first()
                val plan = FolderSequence.plan(versions, FilePreferences(continuation = ContinuationMode.Preferred), WorkOrder())
                assertEquals(listOf("WAV", "WAV/录像文件"), plan.folders.map { it.path })
                val ids = plan.ids
                assertEquals(imported.versionIds, ids)
                // A local silent clock isolates the probe's HTTP reads from ExoPlayer's own buffering.
                clock.writeBytes(server.bytes)
                fun item(id: String) = MediaItem.Builder().setMediaId(id).setUri(Uri.fromFile(clock)).build()
                main {
                    player.setMediaItems(listOf(item(ids[0]), item(ids[0]), item(ids[1])))
                    player.prepare(); player.play()
                }
                until { main { player.isPlaying && !session.state().getBoolean("loudnessBusy") } }
                assertEquals(0.0, gain.get(), 0.0)
                val tone = File(context.cacheDir, "level-preview.wav")
                try {
                    wav(tone, 0.2, 24)
                    tone.readBytes().copyInto(server.bytes)
                } finally { tone.delete() }
                val reads = CacheMetrics.streamOpens.get()
                main { player.moveMediaItem(2, 1); player.seekTo(13_000L) }
                until { CacheMetrics.streamOpens.get() > reads }
                assertEquals(0.0, gain.get(), 0.0)
                main { player.pause(); player.seekToNextMediaItem() }
                until { main { player.currentMediaItem?.mediaId == ids[1] && !session.state().getBoolean("loudnessBusy") } }
                assertEquals(-6.0, gain.get(), 0.01)
                assertEquals(reads + 1, CacheMetrics.streamOpens.get())
                main { cfg.set(DspConfig()); session.refresh() }
                assertEquals(0.0, gain.get(), 0.0)
            } finally {
                main { session.close(); player.release() }
                clock.delete()
                backend.online.account.setApiBase(previous)
            }
        }
    }
    @Test fun preloadStartsInLastThirtySecondsWithoutEffectsAndPlaybackReusesThePrefix() = runBlocking {
        check(context.packageName.endsWith(".uitest"))
        val backend = AndroidBackend.get(context)
        val previous = backend.online.account.state.value.apiBase
        val clock = File(context.cacheDir, "preload-clock.wav")
        val player = main { ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(VersionDataSource.Factory(context, backend)))
            .build().apply { volume = 0f } }
        val session = main { LoudnessSession(context, player, AtomicReference(DspConfig()), AtomicReference(0.0)) }
        OnlineFixtureServer(durationSeconds = 80, sampleRate = 16000).use { server ->
            try {
                backend.online.account.setApiBase(server.base)
                val id = backend.online.importWork("123456").versionIds.single()
                clock.writeBytes(server.bytes)
                val before = CacheMetrics.networkBytes.get()
                main {
                    val local = MediaItem.fromUri(Uri.fromFile(clock))
                    player.setMediaItems(listOf(local, local.buildUpon().setMediaId(id).build()))
                    player.prepare(); player.play()
                }
                withTimeout(10000) { while (!main { player.isPlaying }) delay(50) }
                delay(800)
                main { player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ONE; player.seekTo(52_000L) }
                delay(800)
                assertEquals(before, CacheMetrics.networkBytes.get())
                main { player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_OFF }
                withTimeout(12000) { while (CacheMetrics.networkBytes.get() - before < 640_000L) delay(50) }
                delay(300)
                val loaded = CacheMetrics.networkBytes.get() - before
                assertTrue("read $loaded bytes", loaded in 640_000L..720_000L)
                server.mode = "unauthorized"
                val playback = VersionDataSource.Factory(context, backend).createDataSource()
                try {
                    playback.open(androidx.media3.datasource.DataSpec.Builder().setUri("asmr://version/$id").setLength(640_000L).build())
                    val bytes = ByteArray(640_000)
                    var at = 0
                    while (at < bytes.size) {
                        val count = playback.read(bytes, at, bytes.size-at)
                        assertTrue(count > 0); at += count
                    }
                    assertArrayEquals(server.bytes.copyOf(bytes.size), bytes)
                } finally { playback.close() }
                assertEquals(before + loaded, CacheMetrics.networkBytes.get())

                // Let the real playlist advance and check that the next HTTP
                // read continues after the cached opening, including after a seek.
                server.mode = "normal"
                val requests = server.requests.size
                main {
                    player.replaceMediaItem(1, MediaItem.Builder().setMediaId(id).setUri("asmr://version/$id").build())
                    player.seekTo(77_000L)
                }
                withTimeout(8000) {
                    while (!main { player.isPlaying && player.currentMediaItemIndex == 1 && player.currentPosition > 100 }) delay(50)
                }
                val media = server.requests.drop(requests).filter { it.path.startsWith("/media?") }
                assertTrue("no continuation request", media.isNotEmpty())
                assertTrue("prefix was fetched again", media.all {
                    (it.headers["range"]?.substringAfter("bytes=")?.substringBefore('-')?.toLongOrNull() ?: 0L) >= 640_000L
                })
            } finally {
                main { session.close(); player.release() }
                clock.delete()
                backend.online.account.setApiBase(previous)
            }
        }
    }
    @Test fun serviceAppliesVersionGainWithoutChangingQueueOrPausedPosition() = runBlocking {
        val prefix = "loudness-${System.nanoTime()}"
        val folder = File(context.noBackupFilesDir, "offline").apply { mkdirs() }
        val file = File(folder, "$prefix.wav"); wav(file, 0.2, 20)
        val dao = AndroidBackend.get(context).database.library()
        dao.putWork(LibraryWork(prefix, null, prefix, "Loudness synthetic", rating = "SAFE"))
        dao.putTrack(LibraryTrack("$prefix-t", prefix, "Synthetic 1kHz", ""))
        dao.putVersion(TrackVersion(prefix, "$prefix-t", "wav"))
        dao.putSource(MediaSource(prefix, prefix, null, "test.wav", Uri.fromFile(file).toString(), kind = "local_downloaded"))
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val future = main { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val p = future.get(15, TimeUnit.SECONDS)
        fun command(action: String, args: Bundle = Bundle.EMPTY): SessionResult = main {
            p.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
        }.get(15, TimeUnit.SECONDS)
        val original = command(DspSettings.GET_DSP).extras.getString(DspSettings.JSON)!!
        try {
            main { LibraryPlayback.play(p, listOf(prefix), resume = false, startPositionMs = 1500) }.get(15, TimeUnit.SECONDS)
            withTimeout(10000) { while (!main { p.isPlaying }) delay(50) }
            main { p.pause() }
            // Controller positions are extrapolated between remote updates. Compare the
            // service's persisted position, not an estimated UI clock sampled before its update.
            assertEquals(0, command(LibraryPlayback.SAVE_SESSION).resultCode)
            var position = requireNotNull(dao.session()).positionMs
            withTimeout(5000) {
                var stable = 0
                while (stable < 3) {
                    delay(100)
                    assertEquals(0, command(LibraryPlayback.SAVE_SESSION).resultCode)
                    val next = requireNotNull(dao.session()).positionMs
                    stable = if (next == position) stable+1 else 0
                    position = next
                }
            }
            val cfg = DspConfig(normalize = true, leveler = false)
            assertEquals(0, command(DspSettings.SET_DSP, Bundle().apply { putString(DspSettings.JSON, DspSettings.encode(cfg)) }).resultCode)
            var state = Bundle()
            withTimeout(20000) {
                do { delay(100); state = command(DspSettings.GET_DSP).extras } while (state.getBoolean("loudnessBusy"))
            }
            assertTrue(state.getString("loudnessStatus").orEmpty(), state.getString("loudnessStatus")!!.contains("LUFS"))
            assertEquals(-9.0, state.getDouble("normalizationGainDb"), 0.2)
            assertEquals(prefix, main { p.currentMediaItem!!.mediaId }); assertFalse(main { p.playWhenReady })
            assertEquals(0, command(LibraryPlayback.SAVE_SESSION).resultCode)
            assertEquals(position, requireNotNull(dao.session()).positionMs)
            command(DspSettings.SET_DSP, Bundle().apply { putString(DspSettings.JSON, DspSettings.encode(cfg.copy(normalize = false, leveler = true))) })
            assertEquals(0.0, command(DspSettings.GET_DSP).extras.getDouble("normalizationGainDb"), 0.0)
            // Cache hit and a new target must adjust the same measured version without rescan.
            command(DspSettings.SET_DSP, Bundle().apply { putString(DspSettings.JSON, DspSettings.encode(cfg.copy(targetLufs = -26.0))) })
            withTimeout(10000) { while (command(DspSettings.GET_DSP).extras.getBoolean("loudnessBusy")) delay(50) }
            assertEquals(-12.0, command(DspSettings.GET_DSP).extras.getDouble("normalizationGainDb"), 0.2)
            command(DspSettings.ANALYZE)
            command(DspSettings.CANCEL_ANALYSIS)
            assertFalse(command(DspSettings.GET_DSP).extras.getBoolean("loudnessBusy"))
            main { p.clearMediaItems() }
            assertEquals(0.0, command(DspSettings.GET_DSP).extras.getDouble("normalizationGainDb"), 0.0)
        } finally {
            command(DspSettings.SET_DSP, Bundle().apply { putString(DspSettings.JSON, original) })
            main { p.stop(); p.clearMediaItems(); MediaController.releaseFuture(future) }; scenario.close(); file.delete()
        }
    }
}
