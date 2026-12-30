package com.asmrplayer.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.asmrplayer.android.data.*
import com.asmrplayer.android.library.LibraryIndex
import com.asmrplayer.android.online.OnlineFixtureServer
import com.asmrplayer.android.sync.SyncCatalog
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DailyRecommendationsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun offlineFallbackBaselineSaveAndReset() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val backend = AndroidBackend.get(context)
        val db = backend.database
        val repo = backend.daily
        val dao = db.library()
        val opt = DailyOptions(enabled=true,count=6)
        var saved: String? = null
        try {
            repo.configure(DailyOptions(),reset=true)
            db.withTransaction {
                db.daily().clearDocuments()
                for (id in listOf("daily-1","daily-2")) {
                    dao.putWork(LibraryWork(id,null,"",id,rating="SAFE"))
                    dao.putTrack(LibraryTrack(id,id,"合成音轨","WAV"))
                    dao.putVersion(TrackVersion(id,id,"wav",60000))
                    dao.putSource(MediaSource(id,id,null,"","content://test/$id.wav"))
                    db.metadata().put(CatalogMetadata(id,tagsJson="""["耳かき"]"""))
                }
                dao.putPosition(PlaybackPosition("daily-1",42000,60000))
            }
            repo.configure(opt)
            repo.configure(opt.copy(enabled=false))
            repo.configure(opt)
            assertEquals(42000L,db.daily().history().single().ms)
            val offline = repo.feed(forceOffline=true)
            assertEquals(listOf("daily-2"),offline.items.map { it.workId })
            assertEquals(listOf("掏耳"),repo.preferences().first)
            assertEquals(listOf("daily-2"),repo.versions(offline,FilePreferences(),false))
            saved = repo.save(offline,"合成测试")
            val item = offline.items.single()
            repo.setFavorite(offline,item.key,true)
            assertTrue(dao.work("daily-2")!!.favorite)
            assertEquals(setOf(item.key),repo.favoriteKeys(offline.items,backend.online.account.state.value.apiBase).first())
            repo.setFavorite(offline,item.key,false)
            assertFalse(dao.work("daily-2")!!.favorite)
            val empty = repo.change(offline,item.key,"reject")
            assertTrue(empty.items.isEmpty())
            assertTrue(runCatching { repo.setFavorite(offline,item.key,true) }.isFailure)
            assertFalse(dao.work("daily-2")!!.favorite)
            repo.change(empty,item.key,"reason","heard")
            assertEquals("heard",repo.preferences().second.single().kind)
            repo.restore(item.key)
            repo.configure(opt,reset=true)
            assertTrue(repo.preferences().first.isEmpty())
            assertEquals(42000L,dao.position("daily-1")?.positionMs)
            assertEquals(listOf("daily-2"),db.queueGroups().get(saved)?.ids())
        } finally {
            saved?.let { db.queueGroups().delete(it) }
            repo.configure(DailyOptions(),reset=true)
            db.withTransaction {
                db.openHelper.writableDatabase.execSQL("DELETE FROM playback_positions WHERE versionId='daily-1'")
                db.openHelper.writableDatabase.execSQL("DELETE FROM catalog_metadata WHERE workId IN ('daily-1','daily-2')")
                db.openHelper.writableDatabase.execSQL("DELETE FROM media_sources WHERE id IN ('daily-1','daily-2')")
                db.openHelper.writableDatabase.execSQL("DELETE FROM track_versions WHERE id IN ('daily-1','daily-2')")
                db.openHelper.writableDatabase.execSQL("DELETE FROM tracks WHERE id IN ('daily-1','daily-2')")
                db.openHelper.writableDatabase.execSQL("DELETE FROM works WHERE id IN ('daily-1','daily-2')")
            }
        }
    }

    @Test fun dailyEntryReplacementAndUndo() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val backend = AndroidBackend.get(context)
        val account = backend.online.account
        val oldBase = account.state.value.apiBase
        val repo = backend.daily
        val db = backend.database
        var cardId: String? = null
        OnlineFixtureServer().use { server ->
            val releaseFeed = CountDownLatch(1)
            server.browseResponse = {
                releaseFeed.await(10, TimeUnit.SECONDS)
                val page = org.json.JSONObject(feedPage(1,(123450..123459).toList(),10,20))
                val works = page.getJSONArray("works")
                // Keep the first work incomplete to exercise online filtering.
                for (i in 1 until works.length()) {
                    works.getJSONObject(i).put("tags", org.json.JSONArray().put("雨声"))
                }
                200 to page.toString()
            }
            try {
                runBlocking {
                    account.setApiBase(server.base)
                    repo.configure(DailyOptions(enabled=true,count=6),reset=true)
                }
                ui.onNode(hasText("歌单") and isSelectable()).performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithText("每日推荐").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("每日推荐").performScrollTo().assertIsDisplayed().performClick()
                ui.waitUntil(12000) { ui.onAllNodesWithContentDescription("每日推荐设置").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithContentDescription("加载中").assertIsDisplayed().assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
                releaseFeed.countDown()
                val reject = hasContentDescription("不喜欢 Feed work",substring=true)
                ui.waitUntil(25000) {
                    ui.onAllNodesWithText("暂时没有可推荐的作品").fetchSemanticsNodes().isNotEmpty() ||
                        ui.onAllNodes(reject).fetchSemanticsNodes().isNotEmpty()
                }
                ui.onNodeWithContentDescription("加载中").assertDoesNotExist()
                val feed = runBlocking { repo.feed() }
                assertEquals(6,feed.items.size)
                assertFalse(feed.offline)
                assertTrue((feed.items + feed.reserve).all { it.why.endsWith("雨声") && it.sourceId != "123450" })
                val first = feed.items.first()
                val id = LibraryIndex.id("asmr_one",server.base,requireNotNull(first.sourceId))
                cardId = id
                fun likeButton(checked: Boolean): SemanticsNodeInteraction {
                    val label = (if (checked) "取消喜欢 " else "喜欢 ") + first.title
                    ui.waitUntil(10000) { ui.onAllNodes(hasContentDescription(label) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                    return ui.onNodeWithContentDescription(label).performScrollTo()
                }
                likeButton(false).assertIsOff().performClick()
                likeButton(true).assertIsOn()
                val liked = runBlocking { db.library().work(id)!! }
                assertTrue(liked.favorite)
                assertFalse(liked.inLibrary)
                val catalog = SyncCatalog.load(context,db,JSONObject(),null)
                val record = "work|${catalog.works.getValue(id)}|"
                val sql = db.openHelper.writableDatabase
                assertTrue(catalog.snapshot(sql).getBoolean(record))
                likeButton(true).performClick()
                likeButton(false).assertIsOff()
                assertFalse(catalog.snapshot(sql).getBoolean(record))
                // A remote edit should refresh the icon without replacing today's recommendations.
                runBlocking { db.withTransaction { catalog.apply(sql,JSONObject().put(record,true)) } }
                likeButton(true).assertIsOn()
                assertEquals(feed.items.map { it.key },runBlocking { repo.feed() }.items.map { it.key })
                ui.onAllNodes(reject)[0].performScrollTo().performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithText("撤销").fetchSemanticsNodes().isNotEmpty() }
                assertNotEquals(feed.items.first(),runBlocking { repo.feed() }.items.first())
                ui.onNodeWithText("撤销").performScrollTo().performClick()
                ui.waitUntil(15000) { ui.onAllNodesWithText("撤销").fetchSemanticsNodes().isEmpty() }
                assertEquals(feed,runBlocking { repo.feed() })
                likeButton(true).assertIsOn()
                ui.onNodeWithContentDescription("每日推荐设置").performClick()
                ui.onNodeWithText("推荐来源").assertDoesNotExist()
                ui.onNodeWithText("启用每日推荐").performScrollTo().performClick()
                ui.waitUntil(15000) { !repo.options.value.enabled }
                assertTrue(runBlocking { repo.preferences() }.second.isEmpty())
            } finally {
                releaseFeed.countDown()
                runBlocking {
                    repo.configure(DailyOptions(),reset=true)
                    cardId?.let { id -> db.withTransaction {
                        db.openHelper.writableDatabase.execSQL("DELETE FROM catalog_metadata WHERE workId=?",arrayOf(id))
                        db.openHelper.writableDatabase.execSQL("DELETE FROM works WHERE id=?",arrayOf(id))
                    } }
                    account.setApiBase(oldBase)
                }
            }
        }
    }
}
