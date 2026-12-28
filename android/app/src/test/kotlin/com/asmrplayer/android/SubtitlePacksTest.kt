package com.asmrplayer.android

import com.asmrplayer.android.subtitles.*
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SubtitlePacksTest {

    @Test fun exactYaasIdsAndKnownDirectoriesOnly() {
        fun hit(name: String, dir: String = "DLSite 官中VTT/DLSite 官中VTT 8位数") = catalogHit(
            JSONObject().put("parent", "/guest/SP后端1[音声分区]/LRCs/$dir").put("name", name)
                .put("is_dir", false).put("size", 1024), "RJ01001001")
        assertEquals("official", hit("RJ01001001 example.zip")?.kind)
        assertEquals("arctic", hit("RJ01001001.zip", "北极汉化组汉化LRC合集")?.kind)
        assertNull(hit("RJ010010010.zip"))
        assertNull(hit("RJ01001001.zip", "DLSite 官中VTT/../other"))
        assertNull(hit("RJ01001001.rar"))
        assertNull(hit("RJ01001001.zip", "untrusted"))
        assertTrue(allowedDistribution("https://alist-public-landing-p01.imoutoheaven.org/demo.zip"))
        assertFalse(allowedDistribution("https://alist-public-landing-p01.imoutoheaven.org.invalid/demo.zip"))
        assertFalse(allowedDistribution("http://alist-public.imoutoheaven.org/demo.zip"))
        assertFalse(allowedDistribution("https://user@alist-public.imoutoheaven.org/demo.zip"))
        assertTrue(packTier("official") < packTier("manual"))
        assertTrue(packTier("manual") < packTier("lrclib"))
        assertTrue(packTier("manual") < packTier("github"))
        assertEquals(packTier("ai"), onlineTier("AI汉化/01.lrc"))
        assertEquals(packTier("manual"), onlineTier("汉化组/01.lrc"))
    }

    @Test fun exactAlbumAndGithubFolderOnly() = kotlinx.coroutines.runBlocking {
        val code = "RJ01001001"
        val catalog = SubtitleCatalog { request, _ ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/v2/search") -> """[{"albumName":"RJ010010010","id":1,"trackName":"01","hasSyncedLyrics":true},
                    {"albumName":"RJ01001001","id":2,"trackName":"01","hasSyncedLyrics":true},
                    {"albumName":"RJ01001001","id":3,"trackName":"02","hasSyncedLyrics":false}]"""
                path.endsWith("/get/2") -> """{"albumName":"RJ01001001","id":2,"trackName":"01","syncedLyrics":"[00:01.00]例子"}"""
                path.endsWith("/trees/main") -> """{"tree":[{"type":"blob","path":"RJ01001001/01.srt"},
                    {"type":"blob","path":"RJ01001001/01.ja.srt"},{"type":"blob","path":"RJ010010012/01.srt"},
                    {"type":"blob","path":"RJ01001001/../01.srt"}]}"""
                path.endsWith("/RJ01001001/01.srt") -> "1\n00:00:01,000 --> 00:00:02,000\n例子\n"
                else -> error("unexpected $path")
            }.toByteArray()
        }
        fun checkZip(bytes: ByteArray?, name: String) {
            java.util.zip.ZipInputStream(requireNotNull(bytes).inputStream()).use {
                assertEquals(name, it.nextEntry.name)
                assertNull(it.nextEntry)
            }
        }
        checkZip(catalog.lrclib(code), "01.lrc")
        checkZip(catalog.github(code), "01.srt")
    }

    @Test fun indexesOnlyTheExactWorkAndFixedOrigin() {
        val data = JSONObject("""{"sources":[
            {"key":"ai","dir":"packages/","ids":["rj12345","RJ999999"]},
            {"key":"manual","dir":"/subs/manual/","ids":["RJ012345"]},
            {"key":"manual","dir":"https://other.invalid/","ids":["RJ012345"]},
            {"key":"ai","dir":"../","ids":["RJ012345"]}
        ]}""")
        assertEquals("RJ012345", packCode("rj12345_人工翻译.zip"))
        assertEquals("BJ123456", packCode("bj123456"))
        assertEquals("VJ01023456", packCode("VJ01023456"))
        assertNull(packCode("RJ1234567890"))
        val index = PackIndex(data)
        assertEquals(mapOf(
            "ai" to "https://one.10071008.xyz/packages/RJ012345.zip",
            "manual" to "https://one.10071008.xyz/subs/manual/RJ012345.zip"
        ), index.urls("RJ012345"))
        assertTrue(index.urls("BJ012345").isEmpty())
    }

    @Test fun onlySafeSubtitleEntriesForThisWorkAreListed() {
        val zip = File.createTempFile("pack", ".zip")
        try {
            ZipOutputStream(zip.outputStream()).use { out ->
                for (name in listOf("../bad.srt", "/bad.srt", "README.md", "RJ999999/01.lrc", "RJ012345/01.srt")) {
                    out.putNextEntry(ZipEntry(name))
                    out.write("fixture".toByteArray())
                    out.closeEntry()
                }
            }
            ZipFile(zip).use { assertEquals(listOf("RJ012345/01.srt"), packEntries(it, "RJ012345")) }
        } finally { zip.delete() }
    }
}
