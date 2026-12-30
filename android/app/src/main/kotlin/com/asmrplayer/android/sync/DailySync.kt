package com.asmrplayer.android.sync

import androidx.sqlite.db.SupportSQLiteDatabase
import com.asmrplayer.android.data.DailyFeedback
import com.asmrplayer.android.data.DailyPick
import com.asmrplayer.android.data.decodeFeedback
import com.asmrplayer.android.data.encodeFeedback
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Same optional schema-1 extension as services/daily/sync.rs. */
internal object DailySync {
    private val device = Regex("[A-Za-z0-9_-]{1,64}")
    private val workKey = Regex("(?:(?:[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}:)?(?:RJ|BJ|VJ|asmr:)[0-9]{1,12}|file:[0-9a-f]{64})")
    private val track = Regex("[0-9a-f]{64}")
    private val dates = -100000L..1000000L
    private val stamps = 0L..9_000_000_000_000L

    private fun JSONObject.section(key: String): JSONObject =
        optJSONObject(key) ?: JSONObject().also { put(key,it) }

    private fun sharedKey(key: String, catalog: SyncCatalog): String? =
        if (key.startsWith("local:")) catalog.works[key.removePrefix("local:")]?.let { "file:$it" }
        else key.takeIf(workKey::matches)

    private fun integer(value: Any) = value is Long || value is Int

    fun tracks(doc: JSONObject): Sequence<String> =
        doc.optJSONObject("daily")?.optJSONObject("listening")?.keys()?.asSequence()
            ?.map { it.substringBefore('|') }.orEmpty()

    fun localWorks(doc: JSONObject): Sequence<String> =
        doc.optJSONObject("daily")?.optJSONObject("feedback")?.keys()?.asSequence()
            ?.filter { it.startsWith("file:") }?.map { it.removePrefix("file:") }.orEmpty()

    fun validate(state: JSONObject) {
        if (state.has("reset")) require(integer(state.get("reset")) && state.getLong("reset") in stamps)
        val times = if (state.has("listening")) state.getJSONObject("listening") else JSONObject()
        val feedback = if (state.has("feedback")) state.getJSONObject("feedback") else JSONObject()
        require(times.length()+feedback.length() <= 100000)
        for (key in times.keys()) {
            val day = key.substringAfter('|')
            val counts = times.getJSONObject(key)
            require(track.matches(key.substringBefore('|')) && day.toLongOrNull()?.let { it in dates && it.toString()==day } == true && counts.length() in 1..1000) { "推荐收听统计无效" }
            for (id in counts.keys()) {
                val row = counts.getJSONArray(id)
                require(device.matches(id) && row.length()==2 && integer(row.get(0)) &&
                    row.getLong(0) in 0L..9_000_000_000L && row.get(1) is Boolean) { "推荐收听统计无效" }
            }
        }
        for (key in feedback.keys()) {
            val f = feedback.getJSONObject(key)
            require(f.get("kind") is String && listOf("value", "rating", "title").all { !f.has(it) || f.get(it) is String })
            val kind = f.getString("kind")
            require(workKey.matches(key) && f.get("by") is String && device.matches(f.getString("by")) &&
                integer(f.get("at")) && f.getLong("at") in stamps && integer(f.get("day")) && f.getLong("day") in dates)
            require(kind=="removed" || f.optString("rating") in setOf("SAFE","UNRATED","NSFW"))
            require(f.optString("title").toByteArray().size<=4096 && f.optString("value").toByteArray().size<=1024)
            if(f.has("tags")) {
                val tags = f.getJSONArray("tags")
                require(tags.length() <= 64 && (0 until tags.length()).all { tags.get(it) is String && tags.getString(it).toByteArray().size <= 512 })
            }
            require(when(kind) {
                "work", "heard", "removed" -> f.optString("value").isEmpty()
                "tag", "circle", "voice" -> f.get("value") is String && f.getString("value").isNotBlank()
                else -> false
            }) { "推荐反馈无效" }
        }
    }

    private fun join(counts: JSONObject, id: String, ms: Long, finished: Boolean) {
        val old = counts.optJSONArray(id)
        counts.put(id,JSONArray().put(maxOf(ms,old?.getLong(0) ?: 0L)).put(finished || old?.getBoolean(1)==true))
    }

    fun merge(doc: JSONObject, incoming: JSONObject) {
        val state = doc.section("daily")
        val reset = incoming.optLong("reset")
        if (state.optLong("reset") != reset) {
            if (state.optLong("reset") < reset) doc.put("daily",JSONObject(incoming.toString()))
            return
        }
        incoming.optJSONObject("listening")?.let { times ->
            for (key in times.keys()) {
                val counts = times.getJSONObject(key)
                val target = state.section("listening").section(key)
                for (id in counts.keys()) {
                    val n = counts.getJSONArray(id)
                    join(target,id,n.getLong(0),n.getBoolean(1))
                }
            }
        }
        incoming.optJSONObject("feedback")?.let { choices ->
            val current = state.section("feedback")
            for(key in choices.keys()) {
                val f = choices.getJSONObject(key)
                val old = current.optJSONObject(key)
                if (old==null || f.getLong("at") > old.getLong("at") ||
                    f.getLong("at")==old.getLong("at") && f.getString("by")>old.getString("by")) {
                    current.put(key,JSONObject(f.toString()))
                }
            }
        }
    }

    private fun SupportSQLiteDatabase.readDaily(name: String): String? =
        compileStatement("SELECT (SELECT value FROM daily_documents WHERE name=?)").use {
            it.bindString(1,name)
            it.simpleQueryForString()
        }
    private fun SupportSQLiteDatabase.writeDaily(name: String, value: String) =
        execSQL("INSERT OR REPLACE INTO daily_documents(name,value) VALUES(?,?)",arrayOf(name,value))

    fun capture(db: SupportSQLiteDatabase, doc: JSONObject, id: String, catalog: SyncCatalog) {
        val reset = db.readDaily("syncReset")?.toLong() ?: 0
        var state = doc.optJSONObject("daily") ?: JSONObject()
        if (reset>state.optLong("reset")) state = JSONObject().put("reset",reset)
        val local = mutableMapOf<String, Pair<Long,Boolean>>()
        db.query("SELECT versionId,day,elapsedMs,finished FROM daily_listening WHERE estimated=0").use { cursor ->
            while (cursor.moveToNext()) {
                val version = catalog.versions[cursor.getString(0)] ?: continue
                val key = "$version|${cursor.getLong(1)}"
                val previous = local[key]
                local[key] = (cursor.getLong(2)+(previous?.first ?: 0L)) to
                    (cursor.getInt(3)!=0 || previous?.second==true)
            }
        }
        for ((key,n) in local) join(state.section("listening").section(key),id,n.first,n.second)

        val pending = db.readDaily("feedbackEdits")
        val edits = JSONObject(pending ?: "{}")
        for (f in decodeFeedback(db.readDaily("feedback"))) {
            val key = sharedKey(f.item.key,catalog) ?: continue
            val choices = state.section("feedback")
            val old = choices.optJSONObject(key)
            if (!edits.has(f.item.key) && old!=null) continue
            val at = maxOf(edits.optLong(f.item.key), (old?.getLong("at") ?: 0L)+1)
            edits.remove(f.item.key)
            val row = JSONObject().put("at",at).put("by",id).put("kind",f.kind).put("day",f.day)
                .put("rating",f.item.rating)
            if(f.value.isNotEmpty()) row.put("value",f.value)
            if(f.kind=="work") row.put("tags",JSONArray(f.item.tags.filter { it.toByteArray().size<=512 }.take(64)))
            if(f.item.sourceId!=null && f.item.title.toByteArray().size<=4096) row.put("title",f.item.title)
            choices.put(key,row)
        }
        if (pending!=null) {
            val unmatched = JSONObject()
            for (localKey in edits.keys()) {
                val key = sharedKey(localKey,catalog)
                if (key == null) {
                    if (localKey.startsWith("local:")) unmatched.put(localKey,edits.getLong(localKey))
                    continue
                }
                val choices = state.section("feedback")
                val at = maxOf(edits.getLong(localKey), (choices.optJSONObject(key)?.getLong("at") ?: 0L)+1)
                choices.put(key,JSONObject().put("at",at).put("by",id).put("kind","removed").put("day",0))
            }
            if (unmatched.length()==0) db.execSQL("DELETE FROM daily_documents WHERE name='feedbackEdits'")
            else db.writeDaily("feedbackEdits",unmatched.toString())
        }
        if (state.length()>0) doc.put("daily",state)
    }

    // Only the remote portion is projected. The next capture reads local player samples exclusively.
    fun apply(db: SupportSQLiteDatabase, doc: JSONObject, id: String, catalog: SyncCatalog): Boolean {
        val state = doc.optJSONObject("daily") ?: return false
        val reset = state.optLong("reset") > (db.readDaily("syncReset")?.toLong() ?: 0)
        if (reset) {
            db.execSQL("DELETE FROM daily_listening")
            db.execSQL("DELETE FROM daily_documents WHERE name<>'options'")
            db.writeDaily("syncReset",state.getLong("reset").toString())
            db.writeDaily("seeded","true")
        }
        fun inverse(links: Map<String,String>) = buildMap {
            for ((local,key) in links.toSortedMap()) putIfAbsent(key,local)
        }
        val versions = inverse(catalog.versions)
        val totals = mutableMapOf<String,JSONArray>()
        val times = state.optJSONObject("listening") ?: JSONObject()
        for (key in times.keys().asSequence().sorted()) {
            val version = versions[key.substringBefore('|')] ?: continue
            val counts = times.getJSONObject(key)
            var ms = 0L
            var finished = false
            for (device in counts.keys()) if (device != id) {
                val n = counts.getJSONArray(device)
                ms += n.getLong(0)
                finished = finished || n.getBoolean(1)
            }
            if (ms>0 || finished) totals.getOrPut("remoteTime:$version") { JSONArray() }
                .put(JSONArray().put(key.substringAfter('|').toLong()).put(ms).put(finished))
        }
        val old = mutableMapOf<String,String>()
        db.query("SELECT name,value FROM daily_documents WHERE name GLOB 'remoteTime:*'").use {
            while(it.moveToNext()) old[it.getString(0)] = it.getString(1)
        }
        var historyChanged = false
        for ((key,days) in totals) {
            val raw = days.toString()
            if(old.remove(key)!=raw) {
                db.writeDaily(key,raw)
                historyChanged = true
            }
        }
        for (key in old.keys) db.execSQL("DELETE FROM daily_documents WHERE name=?",arrayOf(key))

        val works = inverse(catalog.works)
        val choices = state.optJSONObject("feedback") ?: JSONObject()
        val known = mutableSetOf<String>()
        var changed = reset
        val negative = decodeFeedback(db.readDaily("feedback")).filterTo(mutableListOf()) { f ->
            val key = sharedKey(f.item.key,catalog) ?: return@filterTo true
            val row = choices.optJSONObject(key) ?: return@filterTo true
            val keep = row.getString("kind")==f.kind && row.optString("value")==f.value &&
                row.getLong("day")==f.day && known.add(key)
            if (!keep) changed = true
            keep
        }
        for (key in choices.keys()) {
            val f = choices.getJSONObject(key)
            val kind = f.getString("kind")
            if (kind=="removed" || key in known) continue
            val localKey: String
            val title: String
            if (key.startsWith("file:")) {
                val target = key.removePrefix("file:")
                val work = works[target] ?: continue
                localKey = "local:$work"
                title = catalog.names[target] ?: "本地作品"
            } else {
                localKey = key
                title = f.optString("title").ifEmpty { key }
            }
            val tags = f.optJSONArray("tags")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()
            val value = f.optString("value")
            val item = DailyPick(localKey,title,
                tags=when(kind) { "tag" -> listOf(value); "work" -> tags; else -> emptyList() },
                voices=if (kind=="voice") listOf(value) else emptyList(),
                circle=if (kind=="circle") value else "",rating=f.getString("rating"))
            negative.add(DailyFeedback(item,f.getLong("day"),"",false,0,null,kind,value))
            changed = true
        }
        if(changed) {
            db.writeDaily("feedback",encodeFeedback(negative.sortedByDescending { it.day }))
            db.writeDaily("syncRevision",UUID.randomUUID().toString())
        }
        if (changed || historyChanged || old.isNotEmpty()) db.writeDaily("syncPreferences",UUID.randomUUID().toString())
        return reset
    }
}
