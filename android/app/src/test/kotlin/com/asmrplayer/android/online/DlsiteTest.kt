package com.asmrplayer.android.online

import org.junit.Assert.*
import org.junit.Test

class DlsiteTest {
    @Test fun productCreditsAndTagsStaySeparateFromMediaIdentity() {
        val body = """[{"workno":"RJ01000001","work_name":"Other"},
            {"workno":"RJ01000002","product_id":"RJ01000002","work_name":"霧の庭","maker_name":"庭園",
            "creaters":{"created_by":[{"name":"作者甲"}],"voice_by":[{"name":"声優乙"}]},
            "genres":[{"name":"ASMR"},"雨","雨"],"regist_date":"2026-10-01 00:00:00",
            "age_category_string":"adult","image_main":{"url":"//img.dlsite.jp/cover.jpg"}}]"""
        val product = Dlsite.parse(body, "RJ01000002")
        assertEquals("作者甲", product.authors)
        assertEquals("庭園", product.work.circle)
        assertEquals("霧の庭", product.work.title)
        assertEquals(listOf("声優乙"), product.work.voices)
        assertEquals(listOf("ASMR", "雨"), product.work.tags)
        assertEquals("https://img.dlsite.jp/cover.jpg", product.work.coverUrl)
        assertEquals("2026-10-01", product.work.release)
        assertEquals("NSFW", product.work.rating)
        assertEquals("", product.work.sourceId)
        assertThrows(OnlineException::class.java) { Dlsite.parse(body, "VJ01000002") }
    }

    @Test fun rejectsAmbiguousCodesAndForeignCoverHosts() {
        assertEquals("BJ000001", Dlsite.code(" bj000001 "))
        assertNull(Dlsite.code("123456"))
        assertNull(Dlsite.code("../RJ123456"))
        assertNull(Dlsite.code("VJ000000"))
        val product = Dlsite.parse("""[{"product_id":"BJ000001","work_name":"Series",
            "image_main":{"url":"https://img.dlsite.jp.example.org/img"}}]""", "BJ000001")
        assertNull(product.work.coverUrl)
    }
}
