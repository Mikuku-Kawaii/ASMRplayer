package com.asmrplayer.android.sync

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SyncProtocolTest {
    private fun journal(device: String) = JSONObject().put("device", device).put("doc", SyncProtocol.empty()).put("baseline", JSONObject())
    @Test fun latestListeningWinsOfflineAndLaterIntentionalRewindSupersedesBoth() {
        val target = "a".repeat(64)
        val key = "position|$target|"
        fun value(ms: Long, time: Long) = JSONObject().put("positionMs", ms).put("completed", false)
            .put("durationMs", 10000).put("updatedMs", time)
        val a = journal("phone")
        val b = journal("pc")
        SyncProtocol.edit(a, key, value(8000, 300))
        SyncProtocol.edit(b, "work|$target|", true)
        SyncProtocol.edit(b, key, value(2000, 100))
        val older = JSONObject(b.getJSONObject("doc").toString())
        for ((local, remote) in listOf(a to b, b to a)) {
            val doc = local.getJSONObject("doc")
            SyncProtocol.merge(doc, remote.getJSONObject("doc"))
            assertEquals(8000L, SyncProtocol.selected(doc).getJSONObject(key).getLong("positionMs"))
        }
        val current = JSONObject().put(key, value(8000, 300))
        a.put("baseline", current)
        SyncProtocol.capture(a, JSONObject().put(key, value(8000, 500).put("durationMs", 0)), setOf(target))
        assertEquals(300L, SyncProtocol.selected(a.getJSONObject("doc")).getJSONObject(key).getLong("updatedMs"))
        SyncProtocol.capture(a, JSONObject().put(key, value(900, 600)), setOf(target))
        SyncProtocol.merge(a.getJSONObject("doc"), older)
        val rows = a.getJSONObject("doc").getJSONObject("records").getJSONArray(key)
        assertEquals(1, rows.length())
        assertEquals(900L, rows.getJSONObject(0).getJSONObject("value").getLong("positionMs"))
    }
    @Test fun batchCaptureSnapshotsTheClockAndUnchangedRecordsKeepTheirRevision() {
        val state = journal("phone")
        val peer = journal("pc")
        SyncProtocol.edit(peer, "work|${"a".repeat(64)}|", true)
        val doc = state.getJSONObject("doc")
        SyncProtocol.merge(doc, peer.getJSONObject("doc"))
        val page = JSONObject()
        for (i in 1..200) page.put("track|${i.toString(16).padStart(64, '0')}|", true)
        SyncProtocol.capture(state, page, emptySet())
        val records = doc.getJSONObject("records")
        for (key in page.keys()) {
            val row = records.getJSONArray(key).getJSONObject(0)
            val prior = row.getJSONObject("context")
            assertEquals(1L, prior.getLong("pc"))
            assertEquals(row.getLong("seq") - 1, prior.optLong("phone"))
        }
        SyncProtocol.capture(state, JSONObject(page.toString()), emptySet())
        SyncProtocol.validate(doc)
        assertEquals(200L, SyncProtocol.vector(doc).getLong("phone"))
    }
    @Test fun concurrentRevisionsAndResolutionAreCommutative() {
        val a = journal("a"); val b = journal("b"); val key = "work|${"a".repeat(64)}|"
        SyncProtocol.edit(a, key, true); SyncProtocol.merge(b.getJSONObject("doc"), a.getJSONObject("doc"))
        SyncProtocol.edit(a, key, false); SyncProtocol.edit(b, key, true)
        val left = JSONObject(a.getJSONObject("doc").toString()); val right = JSONObject(b.getJSONObject("doc").toString())
        SyncProtocol.merge(left, b.getJSONObject("doc")); SyncProtocol.merge(right, a.getJSONObject("doc"))
        assertEquals(left.toString(), right.toString()); assertEquals(2, left.getJSONObject("records").getJSONArray(key).length())
        a.put("doc", left); SyncProtocol.edit(a, key, false); SyncProtocol.merge(right, a.getJSONObject("doc"))
        assertEquals(false, SyncProtocol.selected(right).get(key)); assertEquals(1, right.getJSONObject("records").getJSONArray(key).length())
    }
    @Test fun deletedBookmarksDoNotReturnAndMissingMediaDoesNotDelete() {
        val a = journal("a"); val target = "b".repeat(64); val key = "bookmark|$target|mark"
        val current = JSONObject().put(key, JSONObject().put("positionMs", 1200).put("note", "note").put("createdMs", 1000))
        SyncProtocol.capture(a, current, setOf(target)); val old = JSONObject(a.getJSONObject("doc").toString())
        SyncProtocol.capture(a, JSONObject(), emptySet()); assertFalse(SyncProtocol.selected(a.getJSONObject("doc")).isNull(key))
        a.put("baseline", current); SyncProtocol.capture(a, JSONObject(), setOf(target)); SyncProtocol.merge(a.getJSONObject("doc"), old)
        assertTrue(SyncProtocol.selected(a.getJSONObject("doc")).isNull(key))
    }
}
