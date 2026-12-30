package com.asmrplayer.android.sync
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class SyncInsightsTest {
    private val target="a".repeat(64)
    private val key="position|$target|"
    private val catalog=SyncCatalog(mutableMapOf("local-version" to target),mutableMapOf(),mutableMapOf(target to "合成作品 · 音轨"))
    private fun value()=JSONObject().put("positionMs",4200).put("durationMs",10000).put("updatedMs",2000).put("completed",false).put("deviceName","Windows 电脑")
    private fun document()=SyncProtocol.empty().also { doc ->
        doc.getJSONObject("records").put(key,JSONArray().put(JSONObject().put("device","pc").put("seq",1).put("clock",1).put("context",JSONObject()).put("value",value())))
    }
    @Test fun deletedBookmarkDoesNotNeedItsMissingAudioEvenAfterReplay() {
        val journal = JSONObject().put("device", "pc").put("doc", SyncProtocol.empty())
        val doc = journal.getJSONObject("doc")
        val mark = "bookmark|${"b".repeat(64)}|mark"
        SyncProtocol.edit(journal, mark, JSONObject().put("positionMs", 10).put("createdMs", 1).put("note", "雨"))
        for (id in listOf("b", "c", "d")) SyncProtocol.edit(journal, "position|${id.repeat(64)}|", value())
        val old = JSONObject(doc.toString())
        fun checkPending(marks: Int) {
            val selected = SyncProtocol.selected(doc)
            val details = SyncInsights.describe(doc, JSONObject(), catalog, "phone").first
            val row = SyncProtocol.rows(details.getJSONArray("summary")).single { it.getString("kind") == "bookmark" }
            assertEquals(3 + marks, SyncInsights.pendingCount(selected, catalog.targets))
            assertEquals(marks, row.getInt("pending"))
            val items = SyncProtocol.rows(details.getJSONArray("pendingItems"))
            assertEquals(3 + marks, items.size)
            assertEquals(marks, items.count { it.getString("key") == mark })
        }
        checkPending(1)
        SyncProtocol.edit(journal, mark, JSONObject.NULL)
        SyncProtocol.merge(doc, old)
        checkPending(0)
        assertEquals(JSONObject.NULL, SyncProtocol.selected(doc).get(mark))
    }

    @Test fun onlyNewRemoteProgressCreatesAnOfferAndMetadataDoesNotCountAsAChange() {
        val doc=document()
        val (first,offer)=SyncInsights.describe(doc,JSONObject(),catalog,"android")
        assertEquals("local-version",offer!!.getString("versionId"));assertEquals(4200L,offer.getLong("positionMs"))
        val position=SyncProtocol.rows(first.getJSONArray("summary")).first {it.getString("kind")=="position"}
        assertEquals(1,position.getInt("received"))
        val old=JSONObject().put(key,JSONObject().put("completed",false).put("updatedMs",2000).put("durationMs",0).put("positionMs",4200))
        val (again,resume)=SyncInsights.describe(doc,old,catalog,"android")
        assertNull(resume)
        assertEquals(0,SyncProtocol.rows(again.getJSONArray("summary")).first{it.getString("kind")=="position"}.getInt("received"))
        assertNull(SyncInsights.describe(doc,JSONObject(),catalog,"pc").second)
        assertEquals(offer.getString("id"), SyncInsights.describe(doc,old,catalog,"android",offer).second!!.getString("id"))
        val row = doc.getJSONObject("records").getJSONArray(key).getJSONObject(0)
        row.put("seq", 2).getJSONObject("value").put("positionMs", 5100).put("updatedMs", 3000)
        val next = SyncInsights.describe(doc,old,catalog,"android",offer).second!!
        assertNotEquals(offer.getString("id"), next.getString("id"))
        assertEquals(offer.getString("noticeId"), next.getString("noticeId"))
        assertEquals(5100, next.getInt("positionMs"))
    }
    @Test fun doNotFallBackToOldChapterWhenLatestIsCompletedOrLocal() {
        val doc = document()
        val latest = JSONObject(doc.getJSONObject("records").getJSONArray(key).getJSONObject(0).toString())
        latest.getJSONObject("value").put("updatedMs", 5000).put("completed", true)
        doc.getJSONObject("records").put("position|${"b".repeat(64)}|", JSONArray().put(latest))
        assertNull(SyncInsights.describe(doc, JSONObject(), catalog, "android").second)
        latest.put("device", "android").getJSONObject("value").put("completed", false)
        assertNull(SyncInsights.describe(doc, JSONObject(), catalog, "android").second)
    }
    @Test fun conflictingCompletedAndUnmatchedProgressDoNotOfferPlayback() {
        val doc=document()
        val rows=doc.getJSONObject("records").getJSONArray(key)
        rows.put(JSONObject(rows.getJSONObject(0).toString()).put("device","other"))
        assertNull(SyncInsights.describe(doc,JSONObject(),catalog,"android").second)
        rows.remove(1);rows.getJSONObject(0).getJSONObject("value").put("completed",true)
        assertNull(SyncInsights.describe(doc,JSONObject(),catalog,"android").second)
        rows.getJSONObject(0).getJSONObject("value").put("completed",false)
        val (details,resume)=SyncInsights.describe(doc,JSONObject(),SyncCatalog(mutableMapOf(),mutableMapOf(),mutableMapOf()),"android")
        assertNull(resume);assertEquals(1,details.getJSONArray("pendingItems").length())
    }
}
