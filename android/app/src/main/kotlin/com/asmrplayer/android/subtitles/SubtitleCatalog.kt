package com.asmrplayer.android.subtitles

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal const val YAAS = "https://alist-public.imoutoheaven.org"
private const val ROOT = "/SP后端1[音声分区]/LRCs"
private const val REPO = "jiangdaolia/subtitle-library"
private const val LRCLIB = "https://lrclib.net/api"
private const val MB = 1024 * 1024
private val landing = Regex("""alist-public-landing-p[0-9]{2}\.imoutoheaven\.org""")
private fun safeName(s: String) = s !in listOf("", ".", "..") && s.length <= 512 &&
    s.none { it.isISOControl() || it == '/' || it == '\\' || it == ':' }

internal data class PackTrack(val title: String, val directory: String, val count: Int)
internal data class PackHit(val kind: String, val path: String)

internal fun catalogHit(row: JSONObject, code: String): PackHit? {
    val name = row.optString("name")
    if (!safeName(name) || !name.endsWith(".zip", true) || !name.startsWith(code, true) ||
        packCode(name) != code || row.optBoolean("is_dir", true) || row.optLong("size") > 16L * MB) return null
    val parent = row.optString("parent").removePrefix("/guest")
    if (!parent.startsWith("$ROOT/")) return null
    val sub = parent.removePrefix("$ROOT/")
    if (!sub.split('/').all(::safeName)) return null
    val dir = sub.substringBefore('/')
    val kind = when {
        dir == "DLSite 官中VTT" -> "official"
        dir == "风花雪月汉化组音声LRC合集" -> "fenghua"
        dir == "北极汉化组汉化LRC合集" -> "arctic"
        dir.startsWith("ASMR.One LRC [") -> "one"
        dir.startsWith("whisper ") && dir.contains("AI汉化 LRC") -> "whisper"
        else -> return null
    }
    return PackHit(kind, "$parent/$name")
}

internal fun allowedDistribution(raw: String): Boolean {
    val url = raw.toHttpUrlOrNull() ?: return false
    return url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.port == 443 &&
        (url.host == "alist-public.imoutoheaven.org" || landing.matches(url.host))
}

// Only fixed catalogs can construct requests. Temporary download URLs are checked
// separately and never written to preferences or attached to the ASMR.one client.
internal class SubtitleCatalog(private val request: suspend (Request, Int) -> ByteArray) {
    private suspend fun get(url: String, limit: Int = 2 * MB) =
        request(Request.Builder().url(url).build(), limit)

    private suspend fun yaas(action: String, body: JSONObject): JSONObject {
        val response = request(Request.Builder().url("$YAAS/api/fs/$action")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build(), 2 * MB)
        val result = JSONObject(response.toString(Charsets.UTF_8))
        check(result.getInt("code") == 200)
        return result.getJSONObject("data")
    }

    suspend fun search(code: String): List<PackHit> {
        val hits = mutableListOf<PackHit>()
        for (page in 1..4) {
            val data = yaas("search", JSONObject().put("parent", ROOT).put("keywords", code)
                .put("scope", 0).put("page", page).put("per_page", 100))
            if (data.optInt("total", -1) == 0) break
            val rows = data.getJSONArray("content")
            for (i in 0 until rows.length()) catalogHit(rows.getJSONObject(i), code)?.let(hits::add)
            if (rows.length() < 100 || data.optInt("total") <= page * 100) break
        }
        return hits
    }

    suspend fun download(item: PackHit): ByteArray {
        val info = yaas("get", JSONObject().put("path", item.path))
        require(info.optString("name") == item.path.substringAfterLast('/') &&
            info.getLong("size") in 1..16L * MB)
        val url = info.getString("raw_url")
        require(allowedDistribution(url))
        return get(url, 16 * MB)
    }

    suspend fun github(code: String): ByteArray? {
        val index = JSONObject(get("https://api.github.com/repos/$REPO/git/trees/main?recursive=1")
            .toString(Charsets.UTF_8)).getJSONArray("tree")
        val files = linkedMapOf<String, ByteArray>()
        var left = 32 * MB
        for (i in 0 until index.length()) {
            val item = index.getJSONObject(i)
            val path = item.optString("path")
            val name = path.removePrefix("$code/")
            if (name == path || !safeName(name) || !name.endsWith(".srt") || name.endsWith(".ja.srt") ||
                item.optString("type") != "blob" || item.optLong("size") > 8L * MB) continue
            if (files.size >= 64) break
            val url = requireNotNull("https://raw.githubusercontent.com/$REPO/main/$code".toHttpUrlOrNull())
                .newBuilder().addPathSegment(name).build()
            val bytes = get(url.toString(), minOf(left, 8 * MB))
            left -= bytes.size
            if (bytes.isNotEmpty()) files[name] = bytes
        }
        return archiveFiles(files)
    }

    suspend fun lrclib(code: String): ByteArray? {
        val rows = JSONArray(get("$LRCLIB/v2/search?q=$code").toString(Charsets.UTF_8))
        val files = linkedMapOf<String, ByteArray>()
        for (i in 0 until minOf(20, rows.length())) {
            val row = rows.getJSONObject(i)
            val id = row.optLong("id", -1)
            val name = row.optString("trackName")
            if (id < 0 || row.optString("albumName") != code || !row.optBoolean("hasSyncedLyrics") ||
                row.optBoolean("instrumental") || !safeName(name) || "$name.lrc" in files) continue
            val record = JSONObject(get("$LRCLIB/get/$id").toString(Charsets.UTF_8))
            if (record.optString("albumName") != code || record.optLong("id") != id ||
                record.optString("trackName") != name || record.isNull("syncedLyrics")) continue
            val text = record.optString("syncedLyrics")
            if (text.isNotBlank()) files["$name.lrc"] = text.toByteArray()
        }
        return archiveFiles(files)
    }
}

internal fun archiveFiles(files: Map<String, ByteArray>): ByteArray? {
    if (files.isEmpty()) return null
    require(files.size <= 64 && files.values.sumOf { it.size.toLong() } <= 32L * MB)
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
        for ((name, bytes) in files) {
            require(safeName(name) && bytes.size <= 8 * MB)
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
            require(output.size() <= 16 * MB)
        }
    }
    return output.toByteArray()
}
