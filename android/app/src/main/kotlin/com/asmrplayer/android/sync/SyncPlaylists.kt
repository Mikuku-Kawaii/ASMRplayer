package com.asmrplayer.android.sync

import androidx.sqlite.db.SupportSQLiteDatabase
import com.asmrplayer.android.data.CollectionWork
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal object SyncPlaylists {
    private const val TRACK_LIMIT = 500
    private fun hash(value:String)=SyncProtocol.hex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

    // An ordering that respects every device exists unless the graph has a
    // cycle. Use first appearance to break ties, as on Windows.
    fun compatibleList(lists: List<JSONObject>): JSONObject? {
        val first = lists.first()
        val index = hashMapOf<String, Int>()
        val members = mutableListOf<Any>()
        val edges = mutableListOf<MutableList<Int>>()
        val incoming = mutableListOf<Int>()
        for (list in lists) {
            if (list.getString("name") != first.getString("name") ||
                list.getLong("sortOrder") != first.getLong("sortOrder")) return null
            val items = list.getJSONArray("items")
            var previous = -1
            for (i in 0 until items.length()) {
                val item = items.get(i)
                val id = if (item is JSONObject) item.getString("id") else item as String
                val n = index.getOrPut(id) {
                    members.add(item)
                    edges.add(mutableListOf())
                    incoming.add(0)
                    members.lastIndex
                }
                if (!SyncProtocol.sameValue(members[n], item)) return null
                if (previous >= 0) {
                    edges[previous].add(n)
                    incoming[n]++
                }
                previous = n
            }
        }
        val ready = java.util.PriorityQueue<Int>()
        members.indices.filterTo(ready) { incoming[it] == 0 }
        val ordered = JSONArray()
        while (ready.isNotEmpty()) {
            val i = ready.remove()
            ordered.put(members[i])
            for (next in edges[i]) {
                incoming[next]--
                if (incoming[next] == 0) ready.add(next)
            }
        }
        if (ordered.length() != members.size) return null
        return JSONObject().apply {
            for (field in first.keys()) put(field, first.get(field))
            put("items", ordered)
        }
    }

    // Highest-ranked list first. Respect its order and member settings, then
    // append only previously unseen IDs. Work collections have no track cap.
    fun mergeLists(
        key: String, live: List<JSONObject>, ids: MutableSet<String>,
        changes: MutableList<Pair<String, Any>>,
    ) {
        val first = live.first()
        val items = mutableListOf<Any>()
        val seen = hashSetOf<String>()
        for (list in live) {
            val members = list.getJSONArray("items")
            for (i in 0 until members.length()) {
                val member = members.get(i)
                val id = if (member is JSONObject) member.getString("id") else member as String
                if (seen.add(id)) items.add(member)
            }
        }
        fun copyList(members: List<Any>): JSONObject {
            val copy = JSONObject()
            for (field in first.keys()) if (field != "items") copy.put(field, first.get(field))
            return copy.put("items", JSONArray(members))
        }
        if (key.startsWith("playlist|") && items.size > TRACK_LIMIT) {
            val name = first.getString("name")
            items.drop(TRACK_LIMIT).chunked(TRACK_LIMIT).forEachIndexed { index, chunk ->
                // Use the same continuation ID as Windows for simultaneous
                // offline merges. Reserve existing and deleted IDs.
                val part = index + 2
                val members = chunk.joinToString("")
                var salt = 0
                var id: String
                do {
                    id = "merged-" + hash("$key|$part|$salt|$members")
                    salt++
                } while (!ids.add(id))
                val suffix = "（$part）"
                val count = minOf(name.codePointCount(0, name.length), 80 - suffix.length)
                val title = name.substring(0, name.offsetByCodePoints(0, count)) + suffix
                changes.add("playlist|${hash(id)}|$id" to copyList(chunk).put("name", title))
            }
            changes.add(key to copyList(items.take(TRACK_LIMIT)))
        } else {
            changes.add(key to copyList(items))
        }
    }
    private fun fallback(id:String)=hash("playlist-android|$id")
    private fun key(id:String,versions:Map<String,String>)=versions[id] ?: if(id.startsWith("sync:"))id.removePrefix("sync:") else fallback(id)
    fun valid(identity:String,id:String,value:Any):Boolean {
        if(id.isEmpty()||hash(id)!=identity)return false
        if(value==JSONObject.NULL)return true
        if(value !is JSONObject)return false
        val name=value.opt("name") as? String ?: return false
        val order=value.opt("sortOrder")
        val items=value.optJSONArray("items") ?: return false
        if(name.isBlank()||name.codePointCount(0,name.length)>80||order !is Number||order.toDouble()!=order.toLong().toDouble()||order.toLong() !in 0..1_000_000_000_000)return false
        if((0 until items.length()).any { items.opt(it) !is String })return false
        val ids=(0 until items.length()).map{items.getString(it)}
        return ids.size<=TRACK_LIMIT&&ids.distinct().size==ids.size&&ids.all{it.matches(Regex("[0-9a-f]{64}"))}
    }
    fun validWorks(identity:String,id:String,value:Any):Boolean {
        if(id.isEmpty() || hash(id)!=identity)return false
        if(value==JSONObject.NULL)return true
        if(value !is JSONObject)return false
        val items=value.optJSONArray("items") ?: return false
        val name=value.opt("name") as? String ?: return false
        val order=value.opt("sortOrder") as? Number ?: return false
        if(!com.asmrplayer.android.data.QueueGroup.validName(id, name) || order.toDouble()!=order.toLong().toDouble() || order.toLong() !in 0..1_000_000_000_000)return false
        val seen=hashSetOf<String>()
        return (0 until items.length()).all { i -> runCatching { val w=CollectionWork.parse(items.getJSONObject(i)); w.id.matches(Regex("[0-9a-f]{64}")) && seen.add(w.id) }.getOrDefault(false) }
    }
    fun referenced(values:JSONObject):Set<String> = values.keys().asSequence().filter{(it.startsWith("worklist|") || it.startsWith("playlist|"))&&!values.isNull(it)}.flatMap {
        val items=values.optJSONObject(it)?.optJSONArray("items") ?: JSONArray()
        (0 until items.length()).asSequence().map { i -> items.optJSONObject(i)?.getString("id") ?: items.getString(i) }
    }.toSet()
    fun snapshot(db:SupportSQLiteDatabase,versions:Map<String,String>,result:JSONObject,works:Map<String,String> = emptyMap()) {
        db.query("SELECT id,name,versionIds,sortOrder,workItems FROM queue_groups ORDER BY sortOrder,id").use { rows->
            while(rows.moveToNext()) {
                if(!rows.isNull(4)) {
                    val raw=JSONArray(rows.getString(4))
                    val items=(0 until raw.length()).map { CollectionWork.parse(raw.getJSONObject(it)) }.map { it.copy(id=key(it.id,works)) }.distinctBy { it.id }
                    val id=rows.getString(0)
                    result.put("worklist|${hash(id)}|$id",JSONObject().put("name",rows.getString(1)).put("items",JSONArray(CollectionWork.encode(items))).put("sortOrder",rows.getLong(3)))
                    continue
                }
                val ids=com.asmrplayer.android.data.QueueGroup.decode(rows.getString(2)).map{key(it,versions)}.distinct()
                val id=rows.getString(0)
                result.put("playlist|${hash(id)}|$id",JSONObject().put("name",rows.getString(1)).put("items",JSONArray(ids)).put("sortOrder",rows.getLong(3)))
            }
        }
    }
    fun apply(db:SupportSQLiteDatabase,values:JSONObject,versions:Map<String,String>,works:Map<String,String> = emptyMap()) {
        if (values.keys().asSequence().none { it.startsWith("playlist|") || it.startsWith("worklist|") }) return
        val lookup=mutableMapOf<String,String>()
        db.query("SELECT v.id FROM track_versions v ORDER BY EXISTS(SELECT 1 FROM media_sources s WHERE s.versionId=v.id AND s.available=1) DESC,v.id").use { rows->while(rows.moveToNext()) {
            val id=rows.getString(0);lookup.putIfAbsent(key(id,versions),id);lookup[fallback(id)]=id
        } }
        val workLookup = mutableMapOf<String,String>()
        db.query("SELECT id FROM works ORDER BY inLibrary DESC,id").use { rows -> while(rows.moveToNext()) {
            val id=rows.getString(0); workLookup.putIfAbsent(key(id,works),id);workLookup[fallback(id)]=id
        } }
        for(record in values.keys().asSequence().filter{it.startsWith("playlist|") || it.startsWith("worklist|")}) {
            val isWorks=record.startsWith("worklist|")
            val id=record.split('|')[2]
            if(values.isNull(record)){db.execSQL("DELETE FROM queue_groups WHERE id=? AND (workItems IS NOT NULL)=?",arrayOf(id,if(isWorks) 1 else 0));continue}
            val value=values.getJSONObject(record);val items=value.getJSONArray("items")
            if(isWorks) {
                val members=(0 until items.length()).map { CollectionWork.parse(items.getJSONObject(it)) }.map { it.copy(id=workLookup[it.id] ?: "sync:${it.id}") }
                db.execSQL("INSERT OR REPLACE INTO queue_groups(id,name,versionIds,sortOrder,workItems) VALUES(?,?,'[]',?,?)",arrayOf(id,value.getString("name"),value.getLong("sortOrder"),CollectionWork.encode(members)))
                continue
            }
            val ids=(0 until items.length()).map{items.getString(it).let{key->lookup[key] ?: "sync:$key"}}
            db.execSQL("INSERT OR REPLACE INTO queue_groups(id,name,versionIds,sortOrder) VALUES(?,?,?,?)",arrayOf(id,value.getString("name"),JSONArray(ids).toString(),value.getLong("sortOrder")))
        }
    }
}
