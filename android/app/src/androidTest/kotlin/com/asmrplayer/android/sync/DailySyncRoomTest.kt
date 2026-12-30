package com.asmrplayer.android.sync

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.asmrplayer.android.data.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DailySyncRoomTest {
    @Test fun twoDevicesReplayRestoreAndReset() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun database() = Room.inMemoryDatabaseBuilder(context,LibraryDatabase::class.java).build()
        val a = database()
        val b = database()
        val track = "a".repeat(64)
        val work = "b".repeat(64)
        suspend fun prepare(db: LibraryDatabase, id: String, ms: Long) {
            db.library().putWork(LibraryWork(id,null,"",id,rating="SAFE"))
            db.library().putTrack(LibraryTrack(id,id,"合成音轨","WAV"))
            db.library().putVersion(TrackVersion(id,id,"wav",1000000))
            db.daily().insert(DailyListen(id,20500,false,ms,id=="pc"))
        }
        val phone = SyncProtocol.empty()
        val pc = SyncProtocol.empty()
        fun exchange(db: LibraryDatabase, id: String, doc: JSONObject, other: JSONObject? = null, available: Boolean = true) {
            val sql = db.openHelper.writableDatabase
            val catalog = SyncCatalog(mutableMapOf(id to track),mutableMapOf(id to work),mutableMapOf(work to id))
            if (!available) catalog.works.clear()
            db.runInTransaction {
                DailySync.capture(sql,doc,id,catalog)
                if (other != null) SyncProtocol.merge(doc,JSONObject(SyncProtocol.wire(other).toString()))
                SyncProtocol.validate(doc)
                if (DailySync.apply(sql,doc,id,catalog)) db.dailyClockEpoch.incrementAndGet()
            }
        }
        suspend fun total(db: LibraryDatabase) = db.daily().mergedHistory().filterNot { it.estimated }.sumOf { it.ms }
        try {
            prepare(a,"phone",600000)
            prepare(b,"pc",300000)
            a.library().putPosition(PlaybackPosition("phone",500000,1000000))
            a.daily().insert(DailyListen("phone",20499,true,500000,true))
            val pick = DailyPick("local:phone","private",circle="合成社团",rating="SAFE")
            a.daily().saveFeedback(listOf(DailyFeedback(pick,20500,"private",true,1,null,"circle",pick.circle)))
            exchange(a,"phone",phone)
            val stale = JSONObject(phone.toString())
            val raw = stale.getJSONObject("daily").toString()
            assertFalse(raw.contains("private") || raw.contains("20499") || raw.contains("local:"))
            exchange(b,"pc",pc,phone)
            val revision = b.daily().read("syncRevision")
            assertNotNull(revision)
            exchange(b,"pc",pc,phone)
            assertEquals(revision,b.daily().read("syncRevision"))
            exchange(a,"phone",phone,pc)
            assertEquals(900000L,total(a))
            assertEquals(900000L,total(b))
            assertTrue(a.daily().mergedHistory().any { !it.estimated && it.finished })
            val imported = b.daily().feedback().single()
            assertEquals("local:pc",imported.item.key)
            assertEquals(pick.circle,imported.value)
            assertTrue(imported.valid())
            b.withTransaction {
                b.daily().saveFeedback(emptyList())
                b.daily().markFeedback(imported.item.key)
            }
            exchange(b,"pc",pc,stale,available=false)
            assertNotNull(b.daily().read("feedbackEdits"))
            exchange(b,"pc",pc,stale)
            assertNull(b.daily().read("feedbackEdits"))
            exchange(a,"phone",phone,pc)
            assertTrue(a.daily().feedback().isEmpty())
            assertTrue(b.daily().feedback().isEmpty())
            a.daily().add("phone",20500,120000,false)
            exchange(a,"phone",phone,stale)
            exchange(b,"pc",pc,phone)
            assertEquals(1020000L,total(b))
            assertEquals(300000L,b.daily().history().single().ms)
            a.daily().write(DailyDocument("options","{}"))
            val reset = SyncProtocol.empty().put("daily",JSONObject().put("reset",123))
            exchange(a,"phone",phone,reset)
            exchange(a,"phone",phone,stale)
            assertEquals(1L,a.dailyClockEpoch.get())
            assertTrue(a.daily().mergedHistory().isEmpty())
            assertTrue(a.daily().feedback().isEmpty())
            assertEquals("{}",a.daily().read("options"))
            assertEquals(500000L,a.library().position("phone")?.positionMs)
        } finally {
            a.close()
            b.close()
        }
    }
}
