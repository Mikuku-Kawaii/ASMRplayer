package com.asmrplayer.android.sync

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.asmrplayer.android.data.LibraryDatabase
import com.asmrplayer.android.data.LibraryWork
import com.asmrplayer.android.online.AsmrOneProvider
import com.asmrplayer.android.online.HttpTransport
import com.asmrplayer.android.online.OnlineRepository
import com.asmrplayer.android.online.ProviderAccount
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncJournalTest {
    @Test fun resolutionAndStatusUseTheCommittedJournal() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val sql = db.openHelper.writableDatabase
            val http = HttpTransport(debugLoopback = true)
            val online = OnlineRepository(db, AsmrOneProvider(ProviderAccount(context, http), http))
            val local = readSyncJournal(sql)
            val peer = readSyncJournal(sql)
            val key = "work|${"a".repeat(64)}|"
            SyncProtocol.edit(local, key, true)
            SyncProtocol.edit(peer, key, false)
            SyncProtocol.merge(local.getJSONObject("doc"), peer.getJSONObject("doc"))
            writeSyncJournal(sql, local)
            val repo = SyncRepository(context, db, online)
            assertEquals(key, repo.status().conflicts.single().key)
            val result = repo.resolve(key, peer.getString("device"), 1)
            assertEquals(1, result.records)
            assertEquals(0, result.conflicts.size)
            assertEquals(0, repo.status().conflicts.size)
            assertEquals(false, SyncProtocol.selected(readSyncJournal(sql).getJSONObject("doc")).getBoolean(key))
        } finally { db.close() }
    }

    @Test fun largeLegacyJournalPreservesDeviceRecordsAndAliases() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val sql = db.openHelper.writableDatabase
            val journal = readSyncJournal(sql)
            val device = journal.getString("device")
            val key = "a".repeat(64)
            val padding = "歌单🎧".repeat(450_000)
            SyncProtocol.edit(journal, "library|$key|", true)
            journal.put("doc", SyncProtocol.wire(journal.getJSONObject("doc")))
                .put("aliases", JSONObject().put("works", JSONObject().put("legacy", key)))
                .put("cache", JSONObject().put("fixture", padding))
            sql.execSQL("INSERT INTO device_sync_state(id,json) VALUES(1,?)", arrayOf(journal.toString()))
            runBlocking {
                db.library().putWork(LibraryWork("legacy", null, "", "测试", "", null, false, "SAFE"))
            }
            val loaded = readSyncJournal(sql)
            assertEquals(device, loaded.getString("device"))
            assertEquals(padding, loaded.getJSONObject("cache").getString("fixture"))
            assertEquals(true, SyncProtocol.selected(loaded.getJSONObject("doc")).getBoolean("library|$key|"))
            val catalog = SyncCatalog.load(context, db, loaded.getJSONObject("cache"), loaded.getJSONObject("aliases"))
            assertEquals(key, catalog.works["legacy"])
            val expanded = loaded.getJSONObject("doc")
            writeSyncJournal(sql, loaded)
            assertEquals(true, SyncProtocol.selected(expanded).getBoolean("library|$key|"))
            val reopened = readSyncJournal(sql)
            assertEquals(padding, reopened.getJSONObject("cache").getString("fixture"))
            assertEquals(device, reopened.getString("device"))
            assertEquals(key, reopened.getJSONObject("aliases").getJSONObject("works").getString("legacy"))
            assertEquals(true, SyncProtocol.selected(reopened.getJSONObject("doc")).getBoolean("library|$key|"))
        } finally {
            db.close()
        }
    }
}
