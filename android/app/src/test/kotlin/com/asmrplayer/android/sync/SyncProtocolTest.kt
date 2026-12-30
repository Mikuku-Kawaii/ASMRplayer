package com.asmrplayer.android.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SyncProtocolTest {
    @Test fun compatibleAddsMergeButContradictionsRequireAChoiceAndSequentialEditsDoNot() {
        fun track(i: Int) = i.toString(16).padStart(64, '0')
        fun list(vararg ids: Int) = JSONObject().put("name","雨").put("sortOrder", 1)
            .put("items", JSONArray(ids.map(::track)))
        val a = journal("a")
        val b = journal("b")
        val key = "playlist|${SyncProtocol.hex(java.security.MessageDigest.getInstance("SHA-256").digest("list".toByteArray()))}|list"
        val like = "work|${track(3)}|"
        val mark = "bookmark|${track(1)}|note"
        for ((j, note) in listOf(a to "a", b to "b")) {
            SyncProtocol.edit(j, key, if (j === a) list(1,2,3) else list(1,3,4))
            SyncProtocol.edit(j, like, j === a)
            SyncProtocol.edit(j, mark, JSONObject().put("positionMs",1).put("createdMs",1).put("note", note))
        }
        val doc = a.getJSONObject("doc")
        SyncProtocol.merge(doc, b.getJSONObject("doc"))
        assertTrue(SyncProtocol.mergeConflicts(a, false))
        val rows = doc.getJSONObject("records")
        assertEquals(1, rows.getJSONArray(key).length())
        assertEquals(list(1,2,3,4).getJSONArray("items").toString(),
            SyncProtocol.selected(doc).getJSONObject(key).getJSONArray("items").toString())
        assertEquals(2, rows.getJSONArray(like).length())
        assertEquals(2, rows.getJSONArray(mark).length())
        assertFalse(SyncProtocol.mergeConflicts(a, false))
        assertNull(SyncPlaylists.compatibleList(listOf(list(1,2),list(2,1))))
        assertNull(SyncPlaylists.compatibleList(listOf(list(1,2),list(1,2).put("name","雪"))))
        SyncProtocol.edit(a, like, false)
        SyncProtocol.merge(b.getJSONObject("doc"), doc)
        SyncProtocol.edit(b, like, true)
        SyncProtocol.merge(doc, b.getJSONObject("doc"))
        assertTrue(SyncProtocol.selected(doc).getBoolean(like))
        assertEquals(1, rows.getJSONArray(like).length())
    }

    private fun journal(device: String) = JSONObject().put("device", device).put("doc", SyncProtocol.empty()).put("baseline", JSONObject())

    @Test fun mergeAllPreservesContentAndSplitsFullPlaylistsWithoutTruncation() {
        fun hash(s: String) = SyncProtocol.hex(java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))
        fun track(i: Int) = i.toString(16).padStart(64, '0')
        fun list(name: String, members: List<Any>) =
            JSONObject().put("name", name).put("sortOrder", 2).put("items", JSONArray(members))
        fun work(i: Int, format: String) = JSONObject().put("id", track(i)).put("format", format)
        val a = journal("a")
        val b = journal("b")
        val c = journal("c")
        val playlist = "playlist|${hash("list")}|list"
        val works = "worklist|${hash("works")}|works"
        val mark = "bookmark|${track(0)}|mark"
        val position = "position|${track(0)}|"
        val title = "🎧".repeat(80)
        SyncProtocol.edit(a, playlist, list("旧", listOf(track(12), track(501), track(500))))
        SyncProtocol.edit(b, playlist, list(title, (0 until 500).map(::track)))
        SyncProtocol.edit(a, works, list("旧", listOf(work(1,"flac"), work(2,"flac"))))
        SyncProtocol.edit(b, works, list("新", listOf(work(1,"wav"))))
        val note = JSONObject().put("positionMs", 10).put("createdMs", 1).put("note", "保留")
        SyncProtocol.edit(a, mark, JSONObject(note.toString()).put("note", "旧"))
        SyncProtocol.edit(b, mark, note)
        for (j in listOf(a,b)) {
            val time = if (j == a) 1 else 2
            SyncProtocol.edit(j, position, JSONObject().put("positionMs", time).put("completed", false)
                .put("durationMs", 20).put("updatedMs", time))
        }
        SyncProtocol.edit(c, "work|${track(2)}|", false)
        SyncProtocol.edit(c, "track|${track(2)}|", false)
        SyncProtocol.edit(c, mark, JSONObject.NULL)
        SyncProtocol.edit(c, playlist, JSONObject.NULL)
        val doc = a.getJSONObject("doc")
        for (peer in listOf(c, b)) SyncProtocol.merge(doc, peer.getJSONObject("doc"))
        val old = JSONObject(doc.toString())
        SyncProtocol.mergeAllConflicts(a)
        SyncProtocol.validate(doc)
        val vector = SyncProtocol.vector(doc)
        SyncProtocol.merge(doc, old)
        SyncProtocol.mergeAllConflicts(a)
        for (device in listOf("a","b","c")) assertEquals(vector.getLong(device), SyncProtocol.vector(doc).getLong(device))
        val selected = SyncProtocol.selected(doc)
        val main = selected.getJSONObject(playlist)
        assertEquals(title, main.getString("name"))
        assertEquals((0 until 500).map(::track), List(500) { main.getJSONArray("items").getString(it) })
        val id = "merged-" + hash("$playlist|2|0|${track(501)}${track(500)}")
        val extra = selected.getJSONObject("playlist|${hash(id)}|$id")
        assertEquals("🎧".repeat(77) + "（2）", extra.getString("name"))
        assertEquals(listOf(track(501), track(500)), List(2) { extra.getJSONArray("items").getString(it) })
        val members = selected.getJSONObject(works).getJSONArray("items")
        assertEquals(2, members.length())
        assertEquals("wav", members.getJSONObject(0).getString("format"))
        assertEquals(track(2), members.getJSONObject(1).getString("id"))
        assertEquals("保留", selected.getJSONObject(mark).getString("note"))
        assertEquals(2, doc.getJSONObject("records").getJSONArray(position).length())
        assertFalse(selected.getBoolean("work|${track(2)}|"))
        for (key in doc.getJSONObject("records").keys()) {
            assertTrue(SyncProtocol.conflictChoices(key, doc.getJSONObject("records").getJSONArray(key)).isEmpty())
        }
    }

    @Test fun independentImportsKeepCausalityWhenThePhoneIsReinstalled() {
        val current = JSONObject()
        repeat(1294) { current.put("library|${it.toString(16).padStart(64, '0')}|", true) }
        fun imported(device: String) = journal(device).also { SyncProtocol.capture(it, current, emptySet()) }
        val pc = imported("pc")
        val phone = imported("phone").getJSONObject("doc")
        val reinstalled = imported("reinstalled").getJSONObject("doc")
        val doc = pc.getJSONObject("doc")
        for (peer in listOf(phone, reinstalled, phone)) SyncProtocol.merge(doc, peer)
        val reopened = SyncProtocol.expand(JSONObject(SyncProtocol.wire(doc).toString()))
        pc.put("doc", reopened)
        val records = reopened.getJSONObject("records")
        assertEquals(1294, records.length())
        for (key in records.keys()) assertTrue(SyncProtocol.conflictChoices(key, records.getJSONArray(key)).isEmpty())
        val vector = SyncProtocol.vector(reopened)
        for (device in listOf("pc", "phone", "reinstalled")) assertEquals(1294L, vector.getLong(device))
        val key = current.keys().next()
        val changed = JSONObject(current.toString()).put(key, false)
        SyncProtocol.capture(pc, changed, emptySet())
        for (peer in listOf(phone, reinstalled)) SyncProtocol.merge(reopened, peer)
        assertEquals(1, records.getJSONArray(key).length())
        assertFalse(SyncProtocol.selected(reopened).getBoolean(key))
    }

    @Test fun choicesIgnoreDeviceAndFieldOrderButPreserveRealContentDifferences() {
        fun choices(kind: String, vararg values: Any) = SyncProtocol.conflictChoices(
            "$kind|${"a".repeat(64)}|id",
            JSONArray(values.mapIndexed { index, value ->
                JSONObject().put("device", "dev$index").put("seq", index + 1).put("value", value)
            })
        )
        for (kind in listOf("work", "library", "track")) {
            assertTrue(choices(kind, true, true).isEmpty())
            assertTrue(choices(kind, false, false).isEmpty())
            assertEquals(listOf("dev1", "dev2"), choices(kind, true, false, true).map { it.getString("device") })
        }
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        val list = JSONObject().put("name","雨").put("items", JSONArray(listOf(a,b))).put("sortOrder", 0)
        val other = JSONObject().put("sortOrder", 0L).put("items", JSONArray(listOf(a,b))).put("name","雨")
        assertTrue(choices("playlist", list, other).isEmpty())
        for (change in listOf(
            JSONObject(list.toString()).put("items", JSONArray(listOf(b,a))),
            JSONObject(list.toString()).put("items", JSONArray(listOf(a,"c".repeat(64)))),
            JSONObject(list.toString()).put("name", "雪"),
            JSONObject(list.toString()).put("sortOrder", 1),
            JSONObject.NULL,
        )) assertEquals(2, choices("playlist", list, change).size)
        val member = JSONObject().put("id",a).put("fromSite",true).put("format","wav").put("directory","Disc 1")
        val peer = JSONObject().put("format","wav").put("directory","Disc 1").put("fromSite",true).put("id",a)
        list.put("items", JSONArray().put(member))
        other.put("items", JSONArray().put(peer))
        assertTrue(choices("worklist", list, other).isEmpty())
        peer.put("format","flac")
        assertEquals(2, choices("worklist", list, other).size)
        val note = JSONObject().put("positionMs",1).put("createdMs",2).put("note","雨声")
        val copy = JSONObject().put("note","雨声").put("createdMs",2L).put("positionMs",1L)
        assertTrue(choices("bookmark", note, copy).isEmpty())
        assertEquals(2, choices("bookmark", note, copy.put("note","雷声")).size)
        assertEquals(2, choices("bookmark", note, JSONObject.NULL).size)
        assertTrue(choices("bookmark", JSONObject.NULL, JSONObject.NULL).isEmpty())
        assertTrue(choices("position", note, copy).isEmpty())
    }

    @Test fun reorderedJsonDoesNotCreateALocalEditDuringCapture() {
        val key = "bookmark|${"b".repeat(64)}|mark"
        val state = journal("phone")
        val original = JSONObject().put("positionMs",100).put("note","时间标记").put("createdMs",5)
        val equivalent = JSONObject().put("note","时间标记").put("createdMs",5L).put("positionMs",100L)
        SyncProtocol.capture(state, JSONObject().put(key, original), emptySet())
        SyncProtocol.capture(state, JSONObject().put(key, equivalent), emptySet())
        assertEquals(1L, SyncProtocol.vector(state.getJSONObject("doc")).getLong("phone"))
    }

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
