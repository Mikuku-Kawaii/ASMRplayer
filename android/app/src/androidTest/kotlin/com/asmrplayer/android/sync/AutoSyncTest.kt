package com.asmrplayer.android.sync

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.asmrplayer.android.data.*
import com.asmrplayer.android.library.LibraryRepository
import com.asmrplayer.android.playback.SessionPersistence
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class AutoSyncTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun onlyCommittedLocalChangesRequestSync() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            val library = LibraryRepository(context, db)
            val groups = QueueGroupRepository(db)
            val events = mutableListOf<LocalChange>()
            db.onLocalChange = { events.add(it) }
            db.library().putWork(LibraryWork("w", null, "", "测试"))
            db.library().putTrack(LibraryTrack("t", "w", "录音", ""))
            db.library().putVersion(TrackVersion("v", "t", "wav"))
            assertTrue(runCatching { groups.create("无效", listOf("unknown")) }.isFailure)
            assertTrue(runCatching { library.setFavorite("unknown", true) }.isFailure)
            assertTrue(events.isEmpty())
            library.setMembership("w", false)
            library.setFavorite("w", true)
            library.collections.setVersionFavorite("v", true)
            library.collections.setVersionFavorite("v", true)
            val mark = library.addBookmark("v", 100)
            library.restoreBookmark(mark.copy(note = "改动"))
            library.removeBookmark(mark.id)
            assertEquals(List(6) { LocalChange.EDIT }, events)
            events.clear()
            val list = groups.create("歌单")
            groups.add(list, listOf("v"))
            groups.remove(list, "v")
            groups.rename(list, "改名")
            groups.delete(list)
            val works = groups.create("作品集", works = emptyList())
            groups.addWorks(works, listOf(CollectionWork("w")))
            groups.removeItems(works, setOf("w"))
            assertEquals(List(8) { LocalChange.EDIT }, events)
            events.clear()
            val writer = SessionPersistence(db)
            val session = SessionRecord(queueJson = "[\"v\"]", index = 0, positionMs = 100)
            suspend fun save(position: PlaybackPosition?) {
                val done = CompletableDeferred<Unit>()
                writer.enqueue(session, position, done)
                done.await()
            }
            save(PlaybackPosition("v", 100, 1000, updatedMs = 20))
            save(PlaybackPosition("v", 50, 1000, updatedMs = 10))
            save(null)
            assertEquals(listOf(LocalChange.POSITION), events)
            assertEquals(100L, library.position("v")!!.positionMs)
        } finally { db.close() }
    }

    @Test fun editsOvertakeProgressAndOnlyUploadedBatchesAreSkipped() {
        assumeTrue(context.packageName.endsWith(".drivetest") || context.packageName.endsWith(".uitest"))
        val id = Storage.WEBDAV
        val previous = SyncScheduler.selected(context)
        val original = SyncScheduler.policy(context, id)
        val wm = WorkManager.getInstance(context)
        val prefs = context.getSharedPreferences("device-sync-auto-${id.name}", 0)
        fun batch() = prefs.getLong("batch", 1L)
        fun jobs(number: Long, kind: LocalChange) =
            wm.getWorkInfosForUniqueWork("device-sync-change-$id-$number-$kind").get(10, TimeUnit.SECONDS)
        fun eligible(number: Long) = SyncScheduler.shouldRun(context, id, number, false)
        SyncScheduler.select(context, id)
        try {
            SyncScheduler.save(context, AutoSyncPolicy(periodic = false), id)
            SyncScheduler.changed(context, LocalChange.EDIT)
            assertTrue(jobs(batch(), LocalChange.EDIT).isEmpty())
            SyncScheduler.save(context, AutoSyncPolicy(periodic = true), id)
            val first = batch()
            repeat(12) { SyncScheduler.changed(context, LocalChange.POSITION) }
            assertEquals(300_000L, jobs(first, LocalChange.POSITION).single().initialDelayMillis)
            assertFalse(SyncScheduler.shouldRun(context, id, batch=0L, periodic=true))
            SyncScheduler.save(context, AutoSyncPolicy(periodic = true, positionIntervalMinutes = 2), id)
            val changed = jobs(first, LocalChange.POSITION).single { !it.state.isFinished }
            assertTrue(changed.initialDelayMillis in 1..120_000L)
            assertEquals(2, SyncScheduler.policy(context,id).positionIntervalMinutes)
            repeat(12) { SyncScheduler.changed(context, LocalChange.EDIT) }
            assertEquals(600L, jobs(first, LocalChange.EDIT).single().initialDelayMillis)
            SyncScheduler.save(context, AutoSyncPolicy(periodic = true, positionIntervalMinutes = 15), id)
            assertEquals(600L, jobs(first, LocalChange.EDIT).single().initialDelayMillis)
            assertTrue(eligible(first))
            assertEquals(first, SyncScheduler.attempted(context, id))
            val second = batch()
            SyncScheduler.changed(context, LocalChange.EDIT)
            assertEquals(1, jobs(second, LocalChange.EDIT).size)
            SyncScheduler.result(context, true, id, first)
            assertFalse(eligible(first))
            assertTrue(eligible(second))
            SyncScheduler.result(context, false, id)
            assertTrue(eligible(second))
            SyncScheduler.select(context, Storage.GITHUB)
            assertFalse(eligible(second))
            SyncScheduler.select(context, id)
            assertFalse(eligible(second))
            SyncScheduler.save(context, AutoSyncPolicy(periodic = false), id)
            assertFalse(eligible(batch()))
        } finally {
            SyncScheduler.save(context, original, id)
            SyncScheduler.select(context, previous)
        }
    }
}
