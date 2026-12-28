package com.asmrplayer.android.data

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class WorkOrderTest {
    private fun track(path: String, format: String, name: String) =
        VersionDetail("$path/$name.$format", name, "work", "$name.$format", path, format, true)

    @Test fun offKeepsOneDirectoryAndAllIncludesLargeWorksWithoutTruncatingThem() {
        val prefs = FilePreferences(format = AudioFormatPreference.Wav, continuation = ContinuationMode.All)
        val items = listOf("mp3", "wav").flatMap { fmt ->
            List(150) { track(fmt, fmt, it.toString()) } + List(150) { track("$fmt/录音", fmt, it.toString()) }
        }
        val off = WorkOrder(mode = ContinuationMode.Off)
        assertEquals(items.subList(300, 450).map { it.id }, FolderSequence.plan(items, prefs, off).ids)
        assertEquals(items.subList(150, 300).map { it.id }, FolderSequence.plan(items, prefs, off, items[164].id).ids)
        val plan = FolderSequence.plan(items, prefs, WorkOrder())
        assertEquals(600, plan.ids.distinct().size)
        assertTrue(plan.ids.size <= MAX_PLAYBACK_VERSIONS)
    }

    @Test fun preparedTrackQueueMatchesEveryTappedRowInTheVisibleDirectory() {
        val groups = listOf("wav", "mp3", "特典").map { path ->
            List(5) { track(path, if (path == "wav") "wav" else "mp3", it.toString()) }
        }
        for (mode in ContinuationMode.entries) {
            val prefs = FilePreferences(format = AudioFormatPreference.Wav, continuation = mode)
            val edits = WorkOrder(excluded = setOf("mp3:mp3"))
            for (group in groups) for (items in listOf(group, groups.flatten())) for (explicit in listOf(false, true)) {
                val visible = group.map { it.id }
                val queues = FolderSequence.queues(items, prefs, edits, visible, explicit)
                val work = if (mode == ContinuationMode.Off) visible
                    else FolderSequence.plan(items, prefs, edits, visible.first().takeIf { explicit }).ids
                assertEquals(work, queues.work)
                visible.forEach { id ->
                    assertEquals(FolderSequence.plan(items, prefs, edits, id).ids, queues.fromTrack)
                }
            }
        }
    }

    @Test fun desktopAndAndroidFollowTheSameFolderTree() {
        val cases = JSONArray(File("../../src-tauri/src/services/work_order_cases.json").readText())
        for (i in 0 until cases.length()) {
            val test = cases.getJSONArray(i)
            val input = test.getJSONArray(1)
            val groups = List(input.length()) { index ->
                val row = input.getJSONArray(index)
                List(row.getInt(2)) { track(row.getString(0), row.getString(1), it.toString()) }
            }
            for (mode in listOf(ContinuationMode.All, ContinuationMode.Preferred)) {
                val prefs = FilePreferences(EffectPreference.With, AudioFormatPreference.from(test.getString(2)), mode)
                val expected = test.getString(if (mode == ContinuationMode.Preferred) 3 else 4).split(',')
                    .flatMap { groups[it.toInt()] }.map { it.id }
                assertEquals(test.getString(0) + mode, expected, FolderSequence.plan(groups.flatten(), prefs, WorkOrder()).ids)
            }
        }
    }

    @Test fun manualSelectionAndAlternateStartKeepTheirVersionAndCanRestoreAutomaticOrder() {
        val prefs = FilePreferences(format = AudioFormatPreference.Wav, continuation = ContinuationMode.Preferred)
        val items = listOf("wav", "mp3").flatMap { fmt ->
            listOf(track(fmt,fmt,"10"),track(fmt,fmt,"2"),track("$fmt/录像文件",fmt,"01"))
        } + track("特典","wav","03") + track("试听","mp3","04")
        fun ids(edits: WorkOrder, clicked: String? = null) = FolderSequence.plan(items, prefs, edits, clicked).ids
        assertEquals(listOf(1,0,2).map { items[it].id }, ids(WorkOrder()))
        assertEquals(listOf(4,3,5).map { items[it].id }, ids(WorkOrder(), items[4].id))
        val order = WorkOrder(order=listOf("wav:特典"), included=setOf("wav:特典"), excluded=setOf("wav:wav/录像文件"))
        assertEquals(listOf(6,1,0).map { items[it].id }, ids(order))
        assertEquals(listOf(1,0,2,6).map { items[it].id },
            FolderSequence.plan(items, prefs.copy(includeBonus=true), WorkOrder()).ids)
        assertEquals(items.size, ids(WorkOrder(mode=ContinuationMode.All)).size)
    }
}
