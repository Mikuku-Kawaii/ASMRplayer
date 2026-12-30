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
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncJournalTest {
    @Test fun manualIsRememberedOnlyWhenCheckedAndResetRestoresPrompting() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val sql = db.openHelper.writableDatabase
            val http = HttpTransport(debugLoopback = true)
            val online = OnlineRepository(db, AsmrOneProvider(ProviderAccount(context, http), http))
            val local = readSyncJournal(sql)
            val peer = readSyncJournal(sql)
            val key = "work|${"f".repeat(64)}|"
            SyncProtocol.edit(local, key, true)
            SyncProtocol.edit(peer, key, false)
            writeSyncJournal(sql, local)
            val repo = SyncRepository(context, db, online)
            val id = repo.status().provider
            val doc = peer.getJSONObject("doc")
            repo.finishIncoming(id, SyncProtocol.empty())
            assertEquals(null, repo.status().conflictPrompt)
            repo.finishIncoming(id, doc)
            val first = requireNotNull(repo.status().conflictPrompt)
            assertEquals(null, repo.decideConflicts(id, first, ConflictMode.MANUAL, false).conflictPrompt)
            repo.finishIncoming(id, doc)
            val second = requireNotNull(repo.status().conflictPrompt)
            assertTrue(first != second)
            repo.decideConflicts(id, second, ConflictMode.MANUAL, true)
            val reopened = SyncRepository(context, db, online)
            reopened.finishIncoming(id, doc)
            assertEquals(ConflictMode.MANUAL, reopened.status().conflictMode)
            assertEquals(null, reopened.status().conflictPrompt)
            assertEquals(key, reopened.status().conflicts.single().key)
            reopened.decideConflicts(id, null, ConflictMode.ASK, false)
            reopened.finishIncoming(id, doc)
            val third = requireNotNull(reopened.status().conflictPrompt)
            assertTrue(reopened.decideConflicts(id, third, ConflictMode.AUTOMATIC, true).conflicts.isEmpty())
            val other = readSyncJournal(sql).put("device", "other").put("doc", SyncProtocol.empty())
            SyncProtocol.edit(other, key, false)
            reopened.finishIncoming(id, other.getJSONObject("doc"))
            assertTrue(reopened.status().conflicts.isEmpty())
            assertTrue(SyncProtocol.selected(readSyncJournal(sql).getJSONObject("doc")).getBoolean(key))
        } finally { db.close() }
    }

    @Test fun resetUsesOnlyPersistedDeviceAndBlocksUploadsAfterSystemAccepts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val sql = db.openHelper.writableDatabase
            val http = HttpTransport(debugLoopback = true)
            val online = OnlineRepository(db, AsmrOneProvider(ProviderAccount(context, http), http))
            val sync = SyncRepository(context, db, online)
            val j = readSyncJournal(sql)
            assertEquals(null, sync.resetPlan().device)
            writeSyncJournal(sql, j)
            val plan = sync.resetPlan()
            assertEquals(j.getString("device"), plan.device)
            var clears = 0
            sync.clearData(plan, emptySet(), {}) { clears++; true }
            assertEquals("正在清除应用数据", runCatching { sync.sync() }.exceptionOrNull()?.message)
            assertTrue(runCatching { sync.clearData(plan, emptySet(), {}) { clears++; true } }.isFailure)
            assertEquals(1, clears)
        } finally { db.close() }
    }

    @Test fun supabaseReadsOnlyChangedPeersAndDoesNotUploadOnReceive() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val provider = SupabaseProvider(context)
        val initial = SupabaseProvider.Watch("""{"expiresAt":4102444800}""", "phone", mapOf("pc" to "before"))
        val key = "library|${"a".repeat(64)}|"
        val pc = JSONObject().put("device", "pc").put("doc", SyncProtocol.empty())
        SyncProtocol.edit(pc, key, true)
        val incoming = SyncProtocol.empty()
        val actions = mutableListOf<String>()
        val next = requireNotNull(provider.changes(initial, incoming) { query ->
            actions.add(query.getString("action"))
            when (query.getString("action")) {
                "changes" -> {
                    assertEquals("phone", query.getString("device"))
                    assertEquals("before", query.getJSONObject("versions").getString("pc"))
                    JSONObject("""{"devices":["pc"]}""")
                }
                "select" -> {
                    assertEquals("pc", query.getString("device"))
                    JSONObject().put("device_id", "pc").put("updated_at", "after")
                        .put("sync_data", SyncProtocol.wire(pc.getJSONObject("doc")))
                }
                else -> error("Unexpected upload")
            }
        })
        assertEquals(listOf("changes", "select"), actions)
        assertTrue(SyncProtocol.selected(incoming).getBoolean(key))
        assertEquals("before", initial.versions["pc"])
        assertEquals("after", next.versions["pc"])
        assertEquals(null, provider.changes(next, incoming) { query ->
            assertEquals("changes", query.getString("action"))
            JSONObject("""{"devices":[]}""")
        })
    }

    @Test fun mergeAllReadsEveryCommittedConflictAndSurvivesReplay() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val sql = db.openHelper.writableDatabase
            val http = HttpTransport(debugLoopback = true)
            val online = OnlineRepository(db, AsmrOneProvider(ProviderAccount(context, http), http))
            val local = readSyncJournal(sql).put("device", "pc")
            val peer = readSyncJournal(sql).put("device", "phone")
            val kept = JSONObject()
            val removed = JSONObject()
            repeat(1294) {
                val key = "library|${it.toString(16).padStart(64, '0')}|"
                kept.put(key, true)
                removed.put(key, false)
            }
            SyncProtocol.capture(local, kept, emptySet())
            SyncProtocol.capture(peer.put("baseline", kept), removed, emptySet())
            SyncProtocol.merge(local.getJSONObject("doc"), peer.getJSONObject("doc"))
            writeSyncJournal(sql, local)
            val repo = SyncRepository(context, db, online)
            val status = repo.status()
            assertEquals(1294, status.conflicts.size)
            assertEquals(null, status.conflictPrompt)
            repo.finishIncoming(status.provider, local.getJSONObject("doc"))
            val prompt = requireNotNull(repo.status().conflictPrompt)
            assertEquals(prompt, repo.status().conflictPrompt)
            assertTrue(repo.decideConflicts(status.provider, prompt, ConflictMode.AUTOMATIC, true).conflicts.isEmpty())
            val reopened = SyncRepository(context, db, online)
            assertEquals(ConflictMode.AUTOMATIC, reopened.status().conflictMode)
            assertTrue(runCatching { reopened.decideConflicts(status.provider, prompt, ConflictMode.MANUAL, true) }.isFailure)
            val doc = readSyncJournal(sql).getJSONObject("doc")
            SyncProtocol.merge(doc, local.getJSONObject("doc"))
            val selected = SyncProtocol.selected(doc)
            assertEquals(1294, selected.length())
            assertEquals(2588L, SyncProtocol.vector(doc).getLong("pc"))
            for (key in kept.keys()) {
                assertTrue(selected.getBoolean(key))
                assertEquals(1, doc.getJSONObject("records").getJSONArray(key).length())
            }
        } finally { db.close() }
    }

    @Test fun existingJournalOnlyReportsDistinctConcurrentValues() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".uitest"))
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val sql = db.openHelper.writableDatabase
            val http = HttpTransport(debugLoopback = true)
            val online = OnlineRepository(db, AsmrOneProvider(ProviderAccount(context, http), http))
            val local = readSyncJournal(sql).put("device", "a")
            val phone = readSyncJournal(sql).put("device", "b")
            val reinstalled = readSyncJournal(sql).put("device", "c")
            val key = "library|${"a".repeat(64)}|"
            for (journal in listOf(local, phone, reinstalled)) SyncProtocol.edit(journal, key, true)
            val mixed = "work|${"b".repeat(64)}|"
            SyncProtocol.edit(local, mixed, true)
            SyncProtocol.edit(phone, mixed, false)
            SyncProtocol.edit(reinstalled, mixed, true)
            for (peer in listOf(phone, reinstalled)) {
                SyncProtocol.merge(local.getJSONObject("doc"), peer.getJSONObject("doc"))
            }
            writeSyncJournal(sql, local)
            val repo = SyncRepository(context, db, online)
            val status = repo.status()
            assertEquals(2, status.records)
            val conflict = status.conflicts.single()
            assertEquals(mixed, conflict.key)
            assertEquals(listOf("b", "c"), conflict.choices.map { it.getString("device") })
            assertTrue(runCatching { repo.resolve(key, "c", 1) }.isFailure)
            assertTrue(repo.resolve(mixed, "b", 2).conflicts.isEmpty())
            val after = readSyncJournal(sql).getJSONObject("doc")
            SyncProtocol.merge(after, local.getJSONObject("doc"))
            assertEquals(1, after.getJSONObject("records").getJSONArray(mixed).length())
            assertEquals(false, SyncProtocol.selected(after).getBoolean(mixed))
            assertEquals(true, SyncProtocol.selected(after).getBoolean(key))
        } finally { db.close() }
    }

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
