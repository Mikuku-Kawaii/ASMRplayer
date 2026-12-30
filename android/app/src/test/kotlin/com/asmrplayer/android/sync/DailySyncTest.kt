package com.asmrplayer.android.sync

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class DailySyncTest {
    private fun sample() = JSONObject(File("../../config/daily-sync.json").readText())
    private val bucket = "a".repeat(64) + "|20500"

    @Test fun countersMergeIndependentlyAndRestoringSurvivesReplay() {
        val previous = sample()
        val next = sample()
        val state = next.getJSONObject("daily")
        val counts = state.getJSONObject("listening").getJSONObject(bucket)
        counts.getJSONArray("phone").put(0,720000)
        counts.remove("pc")
        state.getJSONObject("feedback").put("RJ123456",
            JSONObject("""{"at":101,"by":"pc","day":0,"kind":"removed"}"""))
        val result = SyncProtocol.empty()
        for (doc in listOf(previous,next,previous,next)) SyncProtocol.merge(result,doc)
        val merged = SyncProtocol.expand(JSONObject(SyncProtocol.wire(result).toString()))
        SyncProtocol.validate(merged)
        val daily = merged.getJSONObject("daily")
        val times = daily.getJSONObject("listening").getJSONObject(bucket)
        assertEquals(1020000, times.getJSONArray("phone").getInt(0) + times.getJSONArray("pc").getInt(0))
        assertTrue(times.getJSONArray("pc").getBoolean(1))
        assertEquals("removed", daily.getJSONObject("feedback").getJSONObject("RJ123456").getString("kind"))
        SyncProtocol.merge(merged,SyncProtocol.empty().put("daily",JSONObject().put("reset",123)))
        SyncProtocol.merge(merged,previous)
        assertEquals(1,merged.getJSONObject("daily").length())
        assertFalse(SyncProtocol.wire(SyncProtocol.empty()).has("daily"))
    }

    @Test fun invalidFeedbackAndNegativeTimeAreRejected() {
        val bad = sample()
        bad.getJSONObject("daily").getJSONObject("feedback").getJSONObject("RJ123456").put("kind","unknown")
        assertTrue(runCatching { SyncProtocol.validate(bad) }.isFailure)
        val time = sample()
        time.getJSONObject("daily").getJSONObject("listening").getJSONObject(bucket).getJSONArray("phone").put(0,-1)
        assertTrue(runCatching { SyncProtocol.validate(time) }.isFailure)
    }
}
