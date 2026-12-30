package com.asmrplayer.android.data

import org.json.JSONArray
import org.json.JSONObject

internal class DailyTagIndex(val day: Long = 0, val scope: String = "", val rows: Map<String, Pair<String, String>> = emptyMap()) {
    private val ids = buildMap {
        for ((id, names) in rows) for (alias in dailyTags(listOf(names.first,names.second)))
            if (alias !in this) put(alias,id)
    }
    fun raw(tag: String) = rows[ids[tag]]?.first ?: when (tag) {
        "掏耳" -> "耳かき"
        "耳语" -> "囁き"
        "睡眠" -> "睡眠導入"
        "雨声" -> "雨音"
        else -> tag
    }
    fun names(labels: List<String>) = dailyTags(dailyTags(labels).map { rows[ids[it]]?.second ?: it })

    fun json() = JSONObject().put("day",day).put("scope",scope).put("rows",JSONArray(rows.map { (id,names) ->
        JSONArray(listOf(id,names.first,names.second))
    })).toString()

    companion object {
        fun fromResponse(day: Long, scope: String, response: String): DailyTagIndex {
            val a = JSONArray(response)
            val rows = sortedMapOf<String,Pair<String,String>>()
            for (i in 0 until a.length()) {
                val item = a.optJSONObject(i) ?: continue
                val id = item.optString("id")
                val raw = item.optString("name")
                if (id.isBlank() || raw.isBlank()) continue
                val label = item.optJSONObject("i18n")?.optJSONObject("zh-cn")?.optString("name").orEmpty()
                rows[id] = raw to label.ifBlank { raw }
            }
            return DailyTagIndex(day,scope,rows)
        }

        suspend fun load(dao: DailyDao, scope: String): DailyTagIndex {
            val data = dao.read("tag-index")?.let { JSONObject(it) } ?: return DailyTagIndex()
            if (scope != data.getString("scope")) return DailyTagIndex()
            val a = data.getJSONArray("rows")
            val rows = List(a.length()) { a.getJSONArray(it) }.associate {
                it.getString(0) to (it.getString(1) to it.getString(2))
            }
            return DailyTagIndex(data.getLong("day"),scope,rows)
        }
    }
}

data class DailyFeed(val day: Long, val scope: String, val offline: Boolean, val items: List<DailyPick>,
    internal val reserve: List<DailyPick> = emptyList()) {
    fun accepts(otherDay: Long, otherScope: String) = day == otherDay && scope == otherScope
    internal fun filtered(profile: DailyProfile, feedback: List<DailyFeedback>): DailyFeed {
        val excluded = feedback.mapTo(hashSetOf()) { it.item.key }
        fun allowed(p: DailyPick) = p.key !in excluded && p.key !in profile.blocked && (!offline || p.key in profile.local)
        return copy(items = items.filter(::allowed), reserve = reserve.filter(::allowed))
    }
}

internal fun DailyOptions.json() = JSONObject().put("enabled",enabled).put("count",count)
    .put("explore",explore).put("offline",offline).toString()

private fun DailyPick.json() = JSONObject().put("key",key).put("title",title)
    .put("tags",JSONArray(tags)).put("voices",JSONArray(voices)).put("circle",circle)
    .put("cover",cover).put("score",score).put("sourceId",sourceId).put("workId",workId)
    .put("rating",rating).put("favorite",favorite).put("why",why)

private fun JSONObject.strings(key: String) = getJSONArray(key).let { a -> List(a.length()) { a.getString(it) } }
private fun JSONObject.pick() = DailyPick(getString("key"), getString("title"), strings("tags"),
    strings("voices"),getString("circle"),opt("cover") as? String,optDouble("score").takeIf(Double::isFinite),
    opt("sourceId") as? String,opt("workId") as? String,getString("rating"),getBoolean("favorite"),getString("why"))
private fun JSONObject.picks(key: String) = getJSONArray(key).let { a -> List(a.length()) { a.getJSONObject(it).pick() } }
private fun key(offline: Boolean) = if (offline) "offline" else "online"

internal suspend fun DailyDao.options() = read("options")?.let { raw ->
    with(JSONObject(raw)) { DailyOptions(getBoolean("enabled"),getInt("count"),getInt("explore"),getBoolean("offline")) }
} ?: DailyOptions()

internal suspend fun DailyDao.feed(offline: Boolean) = read(key(offline))?.let { raw ->
    with(JSONObject(raw)) { DailyFeed(getLong("day"),getString("scope"),offline,picks("items"),picks("reserve")) }
}
internal suspend fun DailyDao.feedback(): List<DailyFeedback> = decodeFeedback(read("feedback"))
internal fun decodeFeedback(raw: String?): List<DailyFeedback> {
    val a = JSONArray(raw ?: "[]")
    return List(a.length()) { i ->
        with(a.getJSONObject(i)) {
            DailyFeedback(getJSONObject("item").pick(),getLong("day"),getString("scope"),
                getBoolean("offline"),getInt("index"),opt("replacement") as? String,getString("kind"),getString("value"))
        }
    }
}
internal suspend fun DailyDao.saveFeedback(rows: List<DailyFeedback>) {
    write(DailyDocument("feedback", encodeFeedback(rows)))
}
internal fun encodeFeedback(rows: List<DailyFeedback>) = JSONArray(rows.map { f ->
        JSONObject().put("item",f.item.json()).put("day",f.day).put("scope",f.scope).put("offline",f.offline)
            .put("index",f.index).put("replacement",f.replacement).put("kind",f.kind).put("value",f.value)
    }).toString()
internal suspend fun DailyDao.markFeedback(key: String) {
    val edits = JSONObject(read("feedbackEdits") ?: "{}").put(key,System.currentTimeMillis())
    write(DailyDocument("feedbackEdits",edits.toString()))
}
internal suspend fun DailyDao.mergedHistory(): List<DailyHistory> {
    val all = history().toMutableList()
    for ((work, raw) in remoteHistory()) {
        val days = JSONArray(raw)
        for (i in 0 until days.length()) {
            val row = days.getJSONArray(i)
            all += DailyHistory(work,row.getLong(0),false,row.getLong(1),row.getBoolean(2))
        }
    }
    return all
}
internal suspend fun DailyDao.seen(): Map<String, Long> {
    val data = JSONObject(read("seen") ?: "{}")
    return data.keys().asSequence().associateWith(data::getLong)
}
internal suspend fun DailyDao.saveFeed(feed: DailyFeed) {
    val seen = seen().filterValues { it >= feed.day - 30 }.toMutableMap()
    feed.items.forEach { seen[it.key] = feed.day }
    write(DailyDocument("seen", JSONObject(seen).toString()))
    val raw = JSONObject().put("day",feed.day).put("scope",feed.scope)
        .put("items",JSONArray(feed.items.map { it.json() })).put("reserve",JSONArray(feed.reserve.map { it.json() }))
    write(DailyDocument(key(feed.offline), raw.toString()))
}
