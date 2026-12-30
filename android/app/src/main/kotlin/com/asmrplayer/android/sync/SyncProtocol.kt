package com.asmrplayer.android.sync

import org.json.JSONObject
import org.json.JSONArray

internal object SyncProtocol {
    const val LIMIT = 16 * 1024 * 1024
    fun empty() = JSONObject().put("schema", 1).put("records", JSONObject())
    private const val HEX = "0123456789abcdef"
    private val recordKinds = setOf("work", "library", "track", "position", "bookmark", "playlist", "worklist")
    private val targetPattern = Regex("[0-9a-f]{64}")
    fun hex(bytes: ByteArray) = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val n = byte.toInt() and 255
            append(HEX[n ushr 4])
            append(HEX[n and 15])
        }
    }
    private val revisionOrder = compareBy<JSONObject> { it.getLong("clock") }
        .thenBy { it.getString("device") }.thenBy { it.getLong("seq") }
    // Preserve causal siblings until the next edit can supersede them all.
    // Concurrent positions use actual listening time on both platforms.
    private val positionOrder = compareBy<JSONObject> { it.getJSONObject("value").getLong("updatedMs") }
        .thenBy { it.getJSONObject("value").getBoolean("completed") }
        .thenBy { it.getJSONObject("value").getLong("positionMs") }.then(revisionOrder)
    fun samePosition(a: JSONObject, b: JSONObject) =
        a.getLong("positionMs") == b.getLong("positionMs") && a.getBoolean("completed") == b.getBoolean("completed")
    fun rows(array: JSONArray) = (0 until array.length()).map(array::getJSONObject)

    // org.json compares objects by identity and serializes them in insertion
    // order. Windows and Android can write the same object in different orders.
    fun sameValue(a: Any?, b: Any?): Boolean = when {
        a === b -> true
        a == null || b == null -> false
        a is JSONObject && b is JSONObject ->
            a.length() == b.length() && a.keys().asSequence().all { b.has(it) && sameValue(a.get(it), b.get(it)) }
        a is JSONArray && b is JSONArray ->
            a.length() == b.length() && (0 until a.length()).all { sameValue(a.get(it), b.get(it)) }
        a is Number && b is Number -> a.toString() == b.toString()
        else -> a == b
    }

    // Group by payload, keeping the last (selected) revision for each choice.
    // Preserve all siblings in the journal so the next edit supersedes them all.
    fun conflictChoices(key: String, revisions: JSONArray): List<JSONObject> {
        if (revisions.length() < 2 || key.startsWith("position|")) return emptyList()
        val choices = mutableListOf<JSONObject>()
        for (i in revisions.length() - 1 downTo 0) {
            val row = revisions.getJSONObject(i)
            val value = row.get("value")
            if (choices.none { sameValue(it.get("value"), value) }) choices.add(row)
        }
        return if (choices.size > 1) choices.asReversed() else emptyList()
    }

    fun wire(doc: JSONObject):JSONObject {
        val wire=JSONObject().put("schema",doc.getInt("schema"))
        val ordinary=JSONObject()
        val library=JSONObject()
        val playlists=JSONObject()
        val records=doc.getJSONObject("records")
        for (key in records.keys()) (if(key.startsWith("library|")) library else if(key.startsWith("playlist|")) playlists else ordinary).put(key,records.get(key))
        if(library.length()>0) wire.put("libraryRecords",library)
        if(playlists.length()>0)wire.put("playlistRecords",playlists)
        doc.optJSONObject("onlineWorks")?.let { wire.put("onlineWorks",it) }
        doc.optJSONObject("daily")?.let { wire.put("daily",it) }
        return wire.put("records",ordinary)
    }
    fun expand(doc:JSONObject):JSONObject {
        val records=doc.getJSONObject("records")
        for((field,kind) in listOf("libraryRecords" to "library|","playlistRecords" to "playlist|")) {
            val extra=doc.optJSONObject(field) ?: continue
            for(key in extra.keys()){require(key.startsWith(kind)){"同步扩展记录无效"};records.put(key,extra.get(key))}
            doc.remove(field)
        }
        // Older journals ordered all siblings by logical clock.
        for (key in records.keys()) if (key.startsWith("position|")) {
            val array = records.getJSONArray(key)
            if (array.length() > 1) records.put(key, JSONArray(rows(array).sortedWith(positionOrder)))
        }
        return doc
    }
    fun validate(doc: JSONObject) {
        require(doc.getInt("schema") == 1) { "不支持的同步格式" }
        if (doc.has("daily")) DailySync.validate(doc.getJSONObject("daily"))
        doc.optJSONObject("onlineWorks")?.let { works ->
            require(works.length() <= 100000 && works.keys().asSequence().all { SyncCatalog.validDescriptor(it, works.getJSONObject(it)) }) { "在线作品身份无效" }
        }
        val records = doc.getJSONObject("records")
        require(records.length() <= 100000)
        records.keys().forEach { key ->
            val p = key.split('|'); val rows = records.getJSONArray(key)
            require(p.size == 3 && p[0] in recordKinds && targetPattern.matches(p[1]) && p[2].length <= 128 && rows.length() in 1..100)
            for (i in 0 until rows.length()) {
                val r = rows.getJSONObject(i)
                require(r.getString("device").length in 1..64 && r.getLong("seq") in 1..1_000_000_000_000 && r.getLong("clock") in 0..1_000_000_000_000)
                val ctx = r.getJSONObject("context"); require(ctx.length() <= 1000)
                ctx.keys().forEach { require(ctx.getLong(it) in 0..1_000_000_000_000) }
                val v = r.get("value")
                when (p[0]) {
                    "worklist" -> require(SyncPlaylists.validWorks(p[1],p[2],v))
                    "playlist" -> require(SyncPlaylists.valid(p[1],p[2],v))
                    "work", "library", "track" -> require(v is Boolean)
                    "position" -> { require(v is JSONObject && v.get("completed") is Boolean); listOf("positionMs", "durationMs", "updatedMs").forEach { require(v.getLong(it) in 0..9_000_000_000_000) } }
                    "bookmark" -> if (v != JSONObject.NULL) { require(v is JSONObject && v.getLong("positionMs") in 0..9_000_000_000_000 && v.getLong("createdMs") >= 0 && v.getString("note").toByteArray().size <= 64000) }
                }
            }
        }
    }
    fun vector(doc: JSONObject): JSONObject {
        val v = JSONObject(); val records = doc.getJSONObject("records")
        records.keys().forEach { key -> rows(records.getJSONArray(key)).forEach { r ->
            val ctx = r.getJSONObject("context")
            ctx.keys().forEach { v.put(it, maxOf(v.optLong(it), ctx.getLong(it))) }
            val d = r.getString("device"); v.put(d, maxOf(v.optLong(d), r.getLong("seq")))
        } }; return v
    }
    fun fillUnknownRating(item: JSONObject, known: JSONObject?) {
        if (item.optString("rating") == "UNRATED" && known != null) item.put("rating",known.getString("rating"))
    }
    fun completeDescriptor(item:JSONObject, known:JSONObject?) {
        if(!item.has("code") && known?.has("code")==true) item.put("code",known.getString("code"))
        fillUnknownRating(item,known)
        if(!item.has("localKey") && known?.has("localKey")==true) item.put("localKey",known.getString("localKey"))
        val incoming=known?.optJSONObject("tracks") ?: return
        val tracks=item.optJSONObject("tracks") ?: JSONObject().also { item.put("tracks",it) }
        for(key in incoming.keys()) {
            val previous=incoming.getJSONObject(key)
            val ref=tracks.optJSONObject(key)
            if(ref==null) tracks.put(key,previous)
            else if(!ref.has("localKey") && previous.has("localKey")) ref.put("localKey",previous.getString("localKey"))
        }
    }
    fun merge(local: JSONObject, remote: JSONObject) {
        expand(remote)
        validate(remote)
        remote.optJSONObject("daily")?.let { DailySync.merge(local,it) }
        remote.optJSONObject("onlineWorks")?.let { source ->
            val dest=local.optJSONObject("onlineWorks") ?: JSONObject().also { local.put("onlineWorks",it) }
            for (key in source.keys()) {
                val incoming=source.getJSONObject(key)
                val localWork=dest.optJSONObject(key)
                if (localWork==null) dest.put(key,JSONObject(incoming.toString()))
                else completeDescriptor(localWork,incoming)
            }
        }
        val target = local.getJSONObject("records"); val source = remote.getJSONObject("records")
        source.keys().forEach { key ->
            val all = rows(target.optJSONArray(key) ?: JSONArray()).toMutableList()
            rows(source.getJSONArray(key)).forEach { r -> if (all.none { it.getString("device") == r.getString("device") && it.getLong("seq") == r.getLong("seq") }) all.add(r) }
            val live = all.filter { r -> all.none { it.getJSONObject("context").optLong(r.getString("device")) >= r.getLong("seq") } }
                .sortedWith(if (key.startsWith("position|")) positionOrder else revisionOrder)
            target.put(key, JSONArray(live))
        }; validate(local)
    }
    fun selected(doc: JSONObject): JSONObject {
        val result = JSONObject(); val records = doc.getJSONObject("records")
        records.keys().forEach { key -> val rows = records.getJSONArray(key); result.put(key, rows.getJSONObject(rows.length() - 1).get("value")) }
        return result
    }
    fun edit(j: JSONObject, key: String, value: Any) = editBatch(j, listOf(key to value))

    // Read the complete journal after local capture, independent of the UI's
    // visible rows. Apply all new revisions together in the same transaction.
    fun mergeAllConflicts(j: JSONObject) {
        mergeConflicts(j, true)
    }

    fun mergeConflicts(j: JSONObject, resolveChoices: Boolean): Boolean {
        val records = j.getJSONObject("doc").getJSONObject("records")
        val changes = mutableListOf<Pair<String, Any>>()
        val ids = records.keys().asSequence()
            .filter { it.startsWith("playlist|") || it.startsWith("worklist|") }
            .mapTo(hashSetOf()) { it.substringAfterLast('|') }
        for (key in records.keys()) {
            val choices = conflictChoices(key, records.getJSONArray(key))
            if (choices.isEmpty()) continue
            val live = choices.asReversed().mapNotNull { it.optJSONObject("value") }
            when {
                key.startsWith("playlist|") || key.startsWith("worklist|") -> {
                    val compatible = if (live.size == choices.size) SyncPlaylists.compatibleList(live) else null
                    if (compatible != null) SyncPlaylists.mergeLists(key, listOf(compatible), ids, changes)
                    else if (resolveChoices) SyncPlaylists.mergeLists(key, live, ids, changes)
                }
                !resolveChoices -> continue
                key.startsWith("bookmark|") -> changes.add(key to live.first())
                else -> changes.add(key to true)
            }
        }
        editBatch(j, changes)
        return changes.isNotEmpty()
    }

    fun capture(j: JSONObject, current: JSONObject, targets: Set<String>) {
        val baseline = j.getJSONObject("baseline")
        val changes = mutableListOf<Pair<String, Any>>()
        current.keys().forEach { key -> val v = current.get(key)
            if (key.startsWith("position|") && v is JSONObject) {
                val previous = baseline.optJSONObject(key)
                if (previous != null && samePosition(previous, v)) return@forEach
                if (previous == null) {
                    val known = j.getJSONObject("doc").getJSONObject("records").optJSONArray(key)
                    if (known != null && known.getJSONObject(known.length() - 1).getJSONObject("value")
                            .getLong("updatedMs") >= v.getLong("updatedMs")) return@forEach
                }
            }
            if (!sameValue(baseline.opt(key), v) && (baseline.has(key) || v != false)) changes.add(key to v)
        }
        baseline.keys().forEach { key -> if (!current.has(key) && (key.startsWith("worklist|") || key.startsWith("playlist|") || (key.startsWith("bookmark|") && key.split('|')[1] in targets))) changes.add(key to JSONObject.NULL) }
        editBatch(j, changes)
        j.put("baseline", current)
    }

    // Compute the initial vector and clock only once, even for thousands of edits.
    private fun editBatch(j: JSONObject, changes: List<Pair<String, Any>>) {
        if (changes.isEmpty()) return
        val doc = j.getJSONObject("doc"); val context = vector(doc); val device = j.getString("device"); val records = doc.getJSONObject("records"); var clock = 0L
        records.keys().forEach { key -> rows(records.getJSONArray(key)).forEach { clock = maxOf(clock, it.getLong("clock")) } }
        changes.forEach { (key, value) ->
            val seq = context.optLong(device) + 1; clock++
            // Vector entries are numbers. Snapshot them before advancing the device sequence.
            val prior = JSONObject()
            for (id in context.keys()) prior.put(id, context.getLong(id))
            records.put(key, JSONArray().put(JSONObject().put("device", device).put("seq", seq).put("clock", clock).put("context", prior).put("value", value)))
            context.put(device, seq)
        }
    }
}
