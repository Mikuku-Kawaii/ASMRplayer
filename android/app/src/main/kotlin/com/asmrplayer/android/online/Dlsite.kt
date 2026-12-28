package com.asmrplayer.android.online

import com.asmrplayer.android.library.LibraryIndex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Display data only. Store codes must never become ASMR.one media IDs. */
internal object Dlsite {
    data class Product(val work: OnlineWork, val authors: String)

    fun code(input: String): String? = input.trim().uppercase().takeIf {
        LibraryIndex.workCode(it) == it && it.drop(2).any { digit -> digit != '0' }
    }

    private fun names(array: JSONArray?): List<String> = if (array == null) emptyList() else
        (0 until array.length()).mapNotNull { index ->
            val item = array.opt(index)
            ((item as? JSONObject)?.opt("name") as? String ?: item as? String)
                ?.trim()?.takeIf(String::isNotEmpty)
        }.distinct()

    private fun image(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val url = if (raw.startsWith("//")) "https:$raw" else raw
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        return url.takeIf { uri.scheme == "https" && uri.rawUserInfo == null &&
            uri.host in setOf("img.dlsite.jp", "img.dlsite.com") }
    }

    private fun missing() = OnlineException(OnlineError.NOT_FOUND, "ASMR.one 和 DLsite 均未找到该作品编号")
    fun parse(body: String, code: String): Product {
        val items = JSONArray(body)
        val row = (0 until items.length()).asSequence().mapNotNull(items::optJSONObject).firstOrNull {
            (it.opt("workno") as? String ?: it.opt("product_id") as? String) == code &&
                (it.isNull("product_id") || it.opt("product_id") == code)
        } ?: throw missing()
        fun text(key: String) = (row.opt(key) as? String)?.trim().orEmpty()
        val title = text("work_name").ifEmpty { throw OnlineException(OnlineError.SCHEMA_CHANGED, "DLsite 作品缺少标题") }
        val credits = row.optJSONObject("creaters") ?: row.optJSONObject("creators")
        val authors = names(credits?.optJSONArray("created_by")).ifEmpty { names(credits?.optJSONArray("scenario_by")) }
        val tags = names(row.optJSONArray("genres")).ifEmpty { names(row.optJSONArray("genres_replaced")) }
        val cover = image(row.optJSONObject("image_main")?.optString("url"))
            ?: image(row.optJSONObject("image_thum")?.optString("url"))
        val rating = when (text("age_category_string").lowercase()) {
            "adult", "r18", "r-18" -> "NSFW"
            "general", "all" -> "SAFE"
            else -> "UNRATED"
        }
        return Product(OnlineWork("", code, title, text("maker_name"), names(credits?.optJSONArray("voice_by")),
            tags, cover, rating, text("intro_s"), text("regist_date").substringBefore(' ')), authors.joinToString("、"))
    }

    suspend fun fetch(http: HttpTransport, code: String): Product {
        require(code(code) == code)
        val body = try {
            withTimeout(10_000) {
                http.text("https://www.dlsite.com/maniax/api/=/product.json?workno=$code&locale=ja_JP",
                    headers = mapOf("Accept" to "application/json"), followRedirects = false, maxBytes = 2 * 1024 * 1024)
            }
        } catch (_: TimeoutCancellationException) {
            throw OnlineException(OnlineError.NETWORK, "DLsite 作品资料请求超时")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if ((e as? HttpStatusException)?.status == 404) throw missing()
            throw OnlineException(OnlineError.NETWORK, "无法读取 DLsite 作品资料")
        }
        return try { parse(body, code) } catch (_: org.json.JSONException) {
            throw OnlineException(OnlineError.SCHEMA_CHANGED, "DLsite 返回的作品资料无效")
        }
    }
}
