package com.asmrplayer.android.data

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDateTime
import kotlin.math.ln

class DailyRankingTest {
    private fun item(key: String, tags: String, score: Double? = null) =
        DailyPick(key, title = key, tags = dailyTags(tags.split(",")), score = score, sourceId = key)

    private fun DailyProfile.rankForTest(pool: List<DailyPick>, count: Int = 6, feedback: List<DailyFeedback> = emptyList()) =
        rank(pool, feedback, emptyMap(), 5, DailyOptions(count = count))

    @Test fun coldStartChecksMetadataAndBlendsRealCharts() {
        val p = DailyProfile()
        p.noteChart("popular", "热")
        p.noteChart("release", "新")
        val result = p.rankForTest(listOf(
            item("期間限定特典", "耳语", 5.0),
            item("【初回購入特典音声】", "耳语", 5.0),
            item("无标签", "R18", 5.0),
            item(" ", "雨声", 5.0),
            item("热", "耳语", 4.9),
            item("新", "雨声", 4.8),
            item("【特典付き】睡前故事", "剧情", 5.0),
            item("无评分", "掏耳", 0.0),
            item("常规", "睡眠", 4.7),
            item("热", "耳语", 4.9),
            DailyPick("本地", title = "只在本机")
        ))
        assertEquals(6, result.size)
        assertEquals(listOf("【特典付き】睡前故事","热","新","常规"), result.take(4).map { it.key })
        assertEquals("热门榜 · 耳语", result[1].why)
        assertEquals("新作榜 · 雨声", result[2].why)
        assertTrue(result.drop(4).all { it.score == null && "高分" !in it.why })
    }

    @Test fun rotateThemesWithoutDroppingSparseCandidates() {
        val p = DailyProfile()
        for (id in listOf("一","二","三")) p.learn(item(id,"掏耳,耳语,雨声"),600000,false,1,false)
        val main = (1..12).map { item("A$it","掏耳,耳语,主题$it",5.0) }
        assertEquals(12,p.rankForTest(main,12).size)
        val result = p.rankForTest(main + (1..6).map { item("B$it","雨声,小雨$it",4.8) },12)
        assertEquals(18,result.size)
        assertTrue(result.take(12).count { "雨声" in it.tags } in 4..6)
        assertTrue("掏耳" in result[0].why && "耳语" in result[0].why)
    }

    @Test fun creditReasonsRequireDistinctWorksAndRespectFeedback() {
        val p = DailyProfile()
        val one = item("一","雨声").copy(voices=listOf("小雪"),circle="林间")
        val a = one.copy(key="三",score=5.0)
        val b = one.copy(key="四",score=4.0)
        p.learn(one,600000,false,0,false)
        p.learn(one,600000,false,1,false)
        assertEquals("听过雨声",p.rankForTest(listOf(a)).single().why)
        val two = one.copy(key="二")
        p.learn(two,600000,false,2,false)
        val result = p.rankForTest(listOf(a,b))
        assertEquals("常听声优 小雪 · 雨声",result[0].why)
        assertEquals("常听社团 林间 · 雨声",result[1].why)
        val mute = DailyFeedback(two,5,"",false,0,null,"voice","小雪")
        assertEquals("常听社团 林间 · 雨声",p.rankForTest(listOf(a),feedback=listOf(mute)).single().why)
    }

    @Test fun sharedRankingAndLimits() {
        val pool = File("../../config/daily-ranking.tsv").readLines().drop(1).map { line ->
            val c = line.split("|")
            DailyPick(c[0],tags=dailyTags(c[1].split(",")),score=c[2].toDoubleOrNull(),circle=c[3],voices=listOf(c[4]))
        }
        val p = DailyProfile()
        listOf(7200000L,300000L,1200000L).forEachIndexed { i, ms -> p.learn(pool[i],ms,false,0,false) }
        assertEquals(listOf("掏耳"),pool[0].tags)
        assertEquals(ln(91.0)+ln(21.0)/2,p.weights.getValue("掏耳"),0.0000001)
        val result = p.rank(pool,emptyList(),emptyMap(),20000,DailyOptions(count=6))
        assertEquals(listOf("RJ07","RJ06","RJ05","RJ04"),result.map { it.key })
    }

    @Test fun tagDictionaryUsesOriginalForQueriesAndTranslatedForScoring() {
        val index = DailyTagIndex.fromResponse(1,"test","""[{"id":3,"name":"睡眠導入","i18n":{"zh-cn":{"name":"助眠"}}}]""")
        assertEquals("睡眠導入",index.raw("助眠"))
        assertEquals(listOf("助眠"),index.names(listOf("睡眠導入","助眠")))
    }

    @Test fun cutoffAndFeedback() {
        val boundary = LocalDateTime.of(2026,12,29,6,0)
        assertEquals(recommendationDay(boundary),recommendationDay(boundary.minusSeconds(1))+1)
        val p = DailyProfile()
        val one = DailyPick("one",tags=listOf("雨声"))
        val two = one.copy(key="two")
        p.learn(one,29000,false,0,false)
        assertTrue(p.heard.isEmpty())
        p.learn(two,10000,true,0,true)
        assertTrue("two" in p.heard)
        val f = DailyFeedback(one,1,"test",false,0,null,"tag","雨声")
        assertEquals(10.0,f.penalty(two,31),0.0)
        assertEquals(0.0,f.copy(kind="heard",value="").penalty(two,1),0.0)
        assertTrue(p.rank(listOf(one,two),listOf(f),emptyMap(),3,DailyOptions()).isEmpty())
    }
}
