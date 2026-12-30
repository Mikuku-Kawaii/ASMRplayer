package com.asmrplayer.android.sync

import org.json.JSONArray
import org.json.JSONObject

internal object SyncInsights {
    // Keep deletions in the journal for peers, without waiting for the deleted bookmark's audio.
    private fun needsMatch(key: String, selected: JSONObject, targets: Set<String>) =
        !selected.isNull(key) && !key.startsWith("playlist|") && !key.startsWith("worklist|") &&
            key.substringAfter('|').substringBefore('|') !in targets

    fun pendingCount(selected: JSONObject, targets: Set<String>) =
        selected.keys().asSequence().count { needsMatch(it, selected, targets) } +
            SyncPlaylists.referenced(selected).count { it !in targets }

    private val kinds = linkedMapOf("library" to "音频库作品", "work" to "喜欢作品", "track" to "收藏音轨",
        "position" to "收听进度", "bookmark" to "时间标记", "playlist" to "音轨歌单", "worklist" to "作品集")
    private fun normalized(value: Any?): String = when(value) {
        is JSONObject -> value.keys().asSequence().filter { it!="deviceName" && it!="durationMs" }.sorted().joinToString(prefix="{",postfix="}") { JSONObject.quote(it)+":"+normalized(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(prefix="[",postfix="]") { normalized(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }
    fun describe(doc: JSONObject, before: JSONObject, catalog: SyncCatalog, device: String,
                 previous: JSONObject? = null): Pair<JSONObject, JSONObject?> {
        val selected = SyncProtocol.selected(doc)
        val records = doc.getJSONObject("records")
        val keys = selected.keys().asSequence().toList()
        val targets = catalog.targets
        fun pending(key: String) = needsMatch(key, selected, targets)
        val summary = JSONArray()
        for ((kind,label) in kinds) {
            val rows = keys.filter { it.startsWith("$kind|") }
            summary.put(JSONObject().put("kind",kind).put("label",label)
                .put("total",rows.count { !selected.isNull(it) && selected.get(it) != false })
                .put("received",rows.count { normalized(before.opt(it)) != normalized(selected.get(it)) && SyncProtocol.rows(records.getJSONArray(it)).last().getString("device") != device })
                .put("pending",rows.count(::pending)))
        }
        val descriptors=doc.optJSONObject("onlineWorks") ?: JSONObject()
        fun label(target:String):String = catalog.names[target] ?: descriptors.optJSONObject(target)?.optString("title")
            ?: descriptors.keys().asSequence().mapNotNull { key ->
                val work=descriptors.getJSONObject(key)
                work.optJSONObject("tracks")?.optJSONObject(target)?.let { "${work.optString("title")} · ${it.optString("path")}" }
            }.firstOrNull() ?: "尚未匹配的本地内容"
        val pendingItems=JSONArray()
        keys.asSequence().filter(::pending).take(50).forEach { key -> pendingItems.put(JSONObject().put("key",key).put("label",label(key.split('|')[1]))
            .put("kind",key.substringBefore('|')).put("reason","未找到相同音源，请导入原文件或补全在线作品")) }
        val resume = keys.asSequence().filter { it.startsWith("position|") }
            .maxWithOrNull(compareBy<String> { selected.getJSONObject(it).getLong("updatedMs") }.thenBy { it })
            ?.let { key ->
            val rows=records.getJSONArray(key)
            val r=rows.getJSONObject(rows.length()-1);val v=r.getJSONObject("value")
            if (rows.length() > 1 && rows.getJSONObject(rows.length()-2).getJSONObject("value")
                    .getLong("updatedMs") == v.getLong("updatedMs")) return@let null
            val source = r.getString("device")
            if (source == device || v.getBoolean("completed") || v.getLong("positionMs") <= 0) return@let null
            val target=key.split('|')[1]
            val version=catalog.versions.entries.find { it.value==target }?.key ?: return@let null
            val id = "$source:${r.getLong("seq")}:$target"
            val old = before.optJSONObject(key)
            // A pending handoff can move forward without announcing the same track again.
            val pending = previous?.takeIf {
                old != null && it.optString("versionId") == version && it.optString("id").startsWith("$source:") &&
                    it.optLong("updatedMs") == old.optLong("updatedMs") && it.optLong("positionMs") == old.optLong("positionMs")
            }
            if (old != null && (v.getLong("updatedMs") <= old.getLong("updatedMs") || SyncProtocol.samePosition(old, v)) &&
                pending?.optString("id") != id) return@let null
            val notice = pending?.optString("noticeId", pending.optString("id")) ?: id
            JSONObject().put("id", id).put("noticeId", notice).put("versionId",version)
                .put("title",label(target)).put("positionMs",v.getLong("positionMs")).put("updatedMs",v.getLong("updatedMs"))
                .put("deviceName",v.optString("deviceName").takeIf { it.isNotBlank() && it.length<=80 } ?: "其他设备")
        }
        return JSONObject().put("summary",summary).put("pendingItems",pendingItems) to resume
    }
}
