package com.asmrplayer.android

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.asmrplayer.android.backup.BackupRepository
import com.asmrplayer.android.data.*
import com.asmrplayer.android.subtitles.SubtitleRepository
import com.asmrplayer.android.subtitles.SubtitlePacks
import com.asmrplayer.android.subtitles.PackTrack
import com.asmrplayer.android.subtitles.archiveFiles
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class SubtitlePacksDeviceTest {
    @Test fun officialMatchStopsBeforeAiAndBlockedFileFallsBackToHuman() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val code = "RJ01001001"
        var blocked = false
        var warned = false
        val requests = mutableListOf<String>()
        val packs = SubtitlePacks(context, lazy {
            OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                requests.add(path)
                assertNull(request.header("Authorization"))
                assertNull(request.header("Cookie"))
                val bytes = when (path) {
                    "/api/fs/search" -> """{"code":200,"data":{"total":1,"content":[{"is_dir":false,"parent":"/guest/SP后端1[音声分区]/LRCs/DLSite 官中VTT","name":"$code.zip"}]}}""".toByteArray()
                    "/api/fs/get" -> """{"code":200,"data":{"name":"$code.zip","size":1024,"raw_url":"https://alist-public-landing-p01.imoutoheaven.org/official.zip"}}""".toByteArray()
                    "/official.zip" -> requireNotNull(archiveFiles(mapOf("01.lrc" to "[00:01.00]官中".toByteArray())))
                    "/api/index.json" -> """{"sources":[{"key":"ai","dir":"ai/","ids":["$code"]},{"key":"manual","dir":"manual/","ids":["$code"]}]}""".toByteArray()
                    "/manual/$code.zip" -> requireNotNull(archiveFiles(mapOf("02.lrc" to "[00:01.00]人工".toByteArray())))
                    else -> error("Unexpected request $path")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(if (blocked && path == "/official.zip") 403 else 200)
                    .message("fixture").body(bytes.toResponseBody()).build()
            }.build()
        })
        try {
            packs.enable(false)
            assertEquals(1, packs.lookup(code, true, PackTrack("01.wav", "", 2)))
            assertEquals(listOf("/api/fs/search", "/api/fs/get", "/official.zip"), requests)
            blocked = true
            assertEquals(2, packs.lookup(code, true, PackTrack("02.wav", "", 2)) { warned = true })
            assertTrue(warned)
            assertEquals("/manual/$code.zip", requests.last())
            assertEquals(listOf("官中", "人工"), packs.sources("v", code).map { packs.read(it).cues.single().text })
        } finally {
            for (kind in listOf("official", "manual")) {
                context.getSharedPreferences("subtitle-packs", 0).edit().remove("fetched:$code:$kind").apply()
                File(context.cacheDir, "subtitle-packs/$code-$kind.zip").delete()
            }
        }
    }

    // BJ works use only the legacy index. RJ catalogs are covered separately.
    @Test fun failedIndexBacksOffAcrossTracksButAllowsManualRetryAndExpiry() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        var time = 0L
        var calls = 0
        val packs = SubtitlePacks(context, lazy {
            OkHttpClient.Builder().addInterceptor { chain ->
                calls++
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(if (calls < 3) 403 else 200).message("fixture")
                    .body("""{"sources":[]}""".toResponseBody()).build()
            }.build()
        }, now = { time })
        try {
            packs.enable(true)
            assertTrue(runCatching { packs.lookup("BJ012345", false) }.exceptionOrNull()?.message.orEmpty().contains("403"))
            assertTrue(runCatching { packs.lookup("BJ012346", false) }.isFailure)
            assertEquals(1, calls)
            assertTrue(runCatching { packs.lookup("BJ012346", true) }.isFailure)
            assertEquals(2, calls)
            time += 300_001
            assertEquals(0, packs.lookup("BJ012347", false))
            assertEquals(0, packs.lookup("BJ012348", false))
            assertEquals(3, calls)
        } finally { packs.enable(false) }
    }

    @Test fun switchingTracksCancelsTheOldCallWithoutDelayingTheNextLookup() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val started = CountDownLatch(1)
        val cancelled = AtomicBoolean()
        var calls = 0
        val packs = SubtitlePacks(context, lazy {
            OkHttpClient.Builder().addInterceptor { chain ->
                if (++calls == 1) {
                    started.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(10)
                    cancelled.set(chain.call().isCanceled())
                    throw IOException("fixture")
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body("""{"sources":[]}""".toResponseBody()).build()
            }.build()
        })
        try {
            packs.enable(true)
            val old = launch(Dispatchers.IO) { packs.lookup("BJ012345", false) }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            old.cancelAndJoin()
            assertTrue(cancelled.get())
            assertEquals(0, packs.lookup("BJ012346", false))
            assertEquals(2, calls)
        } finally { packs.enable(false) }
    }

    @Test fun anonymousLookupCachesTheIndexAndKeepsValidFilesAfterFailedRefresh() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val index = """{"sources":[{"key":"manual","dir":"human/","ids":["BJ12345"]}]}"""
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { zip ->
            zip.putNextEntry(ZipEntry("01.lrc"))
            zip.write("[00:01.00]译文".toByteArray())
        }
        val paths = mutableListOf<String>()
        var data = buffer.toByteArray()
        val packs = SubtitlePacks(context, lazy {
            OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                assertEquals("one.10071008.xyz", request.url.host)
                assertNull(request.header("Authorization"))
                assertNull(request.header("Cookie"))
                paths += request.url.encodedPath
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body((if (request.url.encodedPath == "/api/index.json") index.toByteArray() else data).toResponseBody())
                    .build()
            }.build()
        })
        val pack = File(context.cacheDir, "subtitle-packs/BJ012345-manual.zip")
        try {
            packs.enable(false)
            assertTrue(runCatching { packs.lookup("BJ012345", false) }.isFailure)
            assertTrue(paths.isEmpty())
            assertEquals(1, packs.lookup("BJ012345", true))
            assertFalse(packs.enabled.value)
            assertEquals("译文", packs.read(packs.sources("v", "BJ012345").single()).cues.single().text)
            packs.enable(true)
            assertEquals(1, packs.lookup("BJ012345", false))
            assertEquals(listOf("/api/index.json", "/human/BJ012345.zip"), paths)
            data = "not a zip".toByteArray()
            assertTrue(runCatching { packs.lookup("BJ012345", true) }.isFailure)
            val source = packs.sources("v", "BJ012345").single()
            assertEquals("译文", packs.read(source).cues.single().text)
        } finally {
            packs.enable(false)
            context.getSharedPreferences("subtitle-packs", 0).edit().remove("fetched:BJ012345:manual").apply()
            pack.delete()
        }
    }

    @Test fun onlinePackIsOptInVersionScopedAndSecondaryToExistingSources() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        val repo = SubtitleRepository(context, db)
        val dao = db.library()
        val dir = File(context.cacheDir, "subtitle-packs").apply { mkdirs() }
        val pack = File(dir, "RJ012345-manual.zip")
        val local = File(dir, "regular.lrc")
        try {
            dao.putWork(LibraryWork("work", null, "", "测试", "RJ012345"))
            dao.putTrack(LibraryTrack("track", "work", "01.wav", "WAV"))
            dao.putVersion(TrackVersion("v1", "track", "wav"))
            dao.putVersion(TrackVersion("v2", "track", "mp3"))
            ZipOutputStream(pack.outputStream()).use { out ->
                for (n in listOf("02", "01")) {
                    out.putNextEntry(ZipEntry("$n.lrc"))
                    out.write("[00:01.00]测试$n".toByteArray())
                    out.closeEntry()
                }
            }
            repo.packs.enable(false)
            assertTrue(repo.sources("v1").first().isEmpty())
            repo.packs.enable(true)
            assertEquals("测试01", repo.load("v1").original!!.cues.first().text)
            local.writeText("[00:01.00]本地")
            dao.putSubtitle(SubtitleSource("primary", "v1", null, "01.lrc", local.toURI().toString(), "01", "lrc"))
            assertEquals("本地", repo.load("v1").original!!.cues.first().text)
            val other = repo.sources("v1").first().first { it.title.endsWith("02.lrc") }
            assertTrue(runCatching { repo.select(SubtitlePreference("v2", other.id)) }.isFailure)
            repo.select(SubtitlePreference("v1", "primary", other.id, offsetMs = 50))
            assertEquals("测试02", repo.load("v1").translation!!.cues.first().text)
            val backup = BackupRepository(context, db).exportBytes()
            val exported = org.json.JSONObject(backup.toString(Charsets.UTF_8))
                .getJSONObject("records").getJSONArray("subtitle_preferences").getJSONObject(0)
            assertEquals("primary", exported.getString("originalId"))
            assertTrue(exported.isNull("translationId"))
            assertEquals(50, exported.getInt("offsetMs"))
            repo.packs.enable(false)
            assertNull(repo.load("v1").translation)
            assertEquals("本地", repo.load("v1").original!!.cues.first().text)
            assertEquals(other.id, dao.subtitlePreference("v1")!!.translationId)
            repo.packs.enable(true)
            repo.select(SubtitlePreference("v1"))
            assertTrue(repo.explicitlyHidden("v1"))
            assertFalse(repo.explicitlyHidden("v2"))
            assertNull(repo.load("v1").original)
        } finally {
            repo.packs.enable(false)
            pack.delete()
            local.delete()
            db.close()
        }
    }
}
