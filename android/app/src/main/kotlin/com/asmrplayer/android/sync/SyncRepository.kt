package com.asmrplayer.android.sync

import android.content.Context
import com.asmrplayer.android.data.LibraryDatabase
import org.json.JSONObject
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class SyncConflict(val key: String, val choices: List<JSONObject>, val label: String)
data class SyncStatus(val provider:Storage, val configured:Boolean, val connected: Boolean, val records: Int, val pending: Int, val conflicts: List<SyncConflict>, val lastSync: Long,
    val autoPolicy: AutoSyncPolicy, val autoError: String, val metadataPending:Int=0, val metadataError:String="", val details:JSONObject=JSONObject(), val resume:JSONObject?=null, val phase:String="", val accountLabel:String?=null)
class SyncRepository(private val context: Context, private val database: LibraryDatabase,
    private val online:com.asmrplayer.android.online.OnlineRepository) {
    @Volatile private var phase = ""
    private val sourceInfo=SyncSourceEnrichment(context,database,online)
    init {
        // Upgrade cleanup for the retired account. Preserve the shared Room journal.
        val legacy=context.getSharedPreferences("google-drive-account",Context.MODE_PRIVATE)
        if(legacy.all.isNotEmpty()) legacy.edit().clear().apply()
        runCatching {
            val store=java.security.KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
            if(store.containsAlias("asmr-google-drive-refresh-v1"))store.deleteEntry("asmr-google-drive-refresh-v1")
        }
    }
    private val providers = mapOf(Storage.GITHUB to GitHubGistProvider(context), Storage.ONEDRIVE to OneDriveProvider(context), Storage.WEBDAV to WebDavProvider(context), Storage.SUPABASE to SupabaseProvider(context))
    private fun selected() = SyncScheduler.selected(context)
    private fun provider(id:Storage) = providers.getValue(id)
    internal fun authorizationRequest(id:Storage) = requireNotNull(provider(id).authorizationRequest())
    fun select(id:Storage) = runGate.withLock {
        SyncScheduler.select(context,id)
        status()
    }
    private val gate = ReentrantLock()
    private val runGate = ReentrantLock()
    private data class JournalSummary(val header: JSONObject, val count: Int, val conflicts: List<SyncConflict>)
    private var summary: JournalSummary? = null
    fun connected() = provider(selected()).getStatus().connected
    fun logout(id:Storage) = runGate.withLock {
        check(id==selected()); provider(id).logout()
        SyncScheduler.discard(context, id)
        gate.withLock { clearResume(id, null) }
        status()
    }
    private fun journal() = readSyncJournal(database.openHelper.readableDatabase)
    // Called under gate. Retain only status fields, never the catalog or baseline.
    private fun currentSummary() = summary ?: summarize(journal()).also { summary = it }
    private fun summarize(j: JSONObject): JournalSummary {
        val records = j.getJSONObject("doc").getJSONObject("records")
        val names = j.optJSONObject("names") ?: JSONObject()
        val conflicts = records.keys().asSequence().filter { !it.startsWith("position|") && records.getJSONArray(it).length() > 1 }.map {
            SyncConflict(it, SyncProtocol.rows(records.getJSONArray(it)), names.optString(it.split('|')[1], "尚未匹配的内容"))
        }.toList()
        val header = JSONObject().put("pending", j.optInt("pending"))
        for (id in Storage.entries) {
            for (key in listOf(lastKey(id), "details_${id.name}", "resume_${id.name}")) {
                if (j.has(key)) header.put(key, j.get(key))
            }
        }
        return JournalSummary(header, records.length(), conflicts)
    }
    fun status(): SyncStatus = gate.withLock {
        val (j, count, conflicts) = currentSummary()
        val id=selected()
        val binding=provider(id).getStatus()
        SyncStatus(id,binding.configured,binding.connected, count, j.optInt("pending"), conflicts, j.optLong(lastKey(id)), SyncScheduler.policy(context,id), SyncScheduler.error(context,id),sourceInfo.pending(),sourceInfo.error(),j.optJSONObject("details_${id.name}") ?: JSONObject(),if(binding.connected) resumeCandidate(j,id,null) else null,phase,binding.label)
    }
    private fun lastKey(id:Storage) = "lastSync_${id.name}"
    private fun exchange(remote: JSONObject? = null, resolution: Triple<String, String, Long>? = null, synced: Storage? = null): Pair<String, JSONObject> = gate.withLock {
        val j = journal(); val cache = j.optJSONObject("cache") ?: JSONObject()
        val catalog = SyncCatalog.load(context, database, cache, j.optJSONObject("aliases"))
        database.runInTransaction {
            val db = database.openHelper.writableDatabase
            catalog.useVerifiedKeys(j.getJSONObject("doc"))
            val before = catalog.snapshot(db)
            SyncProtocol.capture(j, before, catalog.targets)
            val records=j.getJSONObject("doc").getJSONObject("records")
            for(key in records.keys()) if(key.startsWith("position|")) for(row in SyncProtocol.rows(records.getJSONArray(key))) {
                if(row.getString("device")==j.getString("device")) row.getJSONObject("value").put("deviceName","Android · ${android.os.Build.MODEL}".take(80))
            }
            catalog.describeLikes(db,j.getJSONObject("doc"))
            remote?.let { SyncProtocol.merge(j.getJSONObject("doc"), it) }
            resolution?.let { (key, device, seq) ->
                val rows = j.getJSONObject("doc").getJSONObject("records").getJSONArray(key)
                val chosen = SyncProtocol.rows(rows).find { it.getString("device") == device && it.getLong("seq") == seq }
                requireNotNull(chosen) { "记录已变化，请重新同步后选择" }
                SyncProtocol.edit(j, key, chosen.get("value"))
            }
            val doc = j.getJSONObject("doc"); SyncProtocol.validate(doc)
            val selected=SyncProtocol.selected(doc)
            val base=context.getSharedPreferences("online-account",Context.MODE_PRIVATE).getString("base",null) ?: com.asmrplayer.android.online.ProviderAccount.DEFAULT_BASE
            catalog.restoreLikes(db, doc, selected, base)
            catalog.apply(db, selected, before)
            val targets=catalog.targets
            j.put("baseline", catalog.snapshot(db)).put("cache", cache)
            j.put("pending", doc.getJSONObject("records").keys().asSequence().count { !it.startsWith("playlist|") && !it.startsWith("worklist|") && it.split('|')[1] !in targets } + SyncPlaylists.referenced(selected).count { it !in targets })
            for (key in selected.keys().asSequence().filter { (it.startsWith("playlist|") || it.startsWith("worklist|")) && !selected.isNull(it) }) catalog.names[key.split('|')[1]]="歌单 · ${selected.getJSONObject(key).getString("name")}"
            j.put("names",JSONObject(catalog.names))
            if (remote != null || resolution != null) {
                val id=synced ?: this.selected()
                val key = "resume_${id.name}"
                val (details,resume)=SyncInsights.describe(doc,before,catalog,j.getString("device"),j.optJSONObject(key))
                j.put("details_${id.name}",details)
                if (resume == null) j.remove(key) else j.put(key, resume)
            }
            if (synced != null) j.put(lastKey(synced), System.currentTimeMillis())
            writeSyncJournal(db, j)
        }
        // Publish only after commit so the next status() can skip reloading the journal.
        summary = summarize(j)
        j.getString("device") to j.getJSONObject("doc")
    }
    fun resolve(key: String, device: String, seq: Long): SyncStatus {
        exchange(resolution = Triple(key, device, seq))
        database.onLocalChange(com.asmrplayer.android.data.LocalChange.EDIT)
        return status()
    }
    fun sync(id:Storage = selected()): SyncStatus = runSync(id,null)
    internal fun syncAutomatically(id: Storage, batch: Long, periodic: Boolean) = runGate.withLock {
        // Another run may have uploaded this batch while the worker was waiting.
        if (SyncScheduler.shouldRun(context, id, batch, periodic) && connected()) {
            runSyncLocked(id, null)
        }
    }
    internal fun syncAuthorized(id:Storage,input:LoginInput): SyncStatus = runSync(id,input)
    private fun runSync(id:Storage,input:LoginInput?): SyncStatus {
        check(runGate.tryLock()) { "同步正在进行" }
        return try { runSyncLocked(id, input) } finally { runGate.unlock() }
    }
    private fun runSyncLocked(id:Storage,input:LoginInput?): SyncStatus {
        try {
            check(id==selected()) { "存储方式已切换，请重试" }
            SyncScheduler.confirm(context,id)
            val provider=provider(id)
            val batch = SyncScheduler.attempted(context,id)
            phase="正在读取凭据"
            val token = if(input==null) provider.accessToken() else {
                provider.login(input).also { SyncScheduler.onLogin(context,id) }
            }
            phase="正在整理本机数据"
            val (device, merged) = exchange()
            phase="正在上传与拉取"
            provider.exchangeSyncData(token,device,merged)
            phase="正在应用同步数据"
            exchange(merged, synced = id)
            sourceInfo.complete()
            SyncScheduler.result(context,true,id,batch)
            phase=""
            return status()
        } catch(e:Exception) {
            SyncScheduler.result(context,false,id)
            throw e
        } finally { phase="" }
    }
    fun resumeCandidate(id:Storage, expectedId:String?):JSONObject? = gate.withLock {
        check(id==selected()) { "存储方式已切换" }
        // A click must validate the committed revision even when a different
        // repository wrote the offer after our last status poll.
        val committed = journal()
        summary = summarize(committed)
        resumeCandidate(committed, id, expectedId)
    }
    private fun resumeCandidate(j: JSONObject, id:Storage, expectedId:String?):JSONObject? {
        val value=j.optJSONObject("resume_${id.name}") ?: return null
        if(expectedId!=null) check(value.optString("id")==expectedId) { "收听位置已更新，请重试" }
        val current=database.openHelper.readableDatabase.query("""
            SELECT p.positionMs,p.updatedMs FROM playback_positions p WHERE p.versionId=? AND p.completed=0
            AND EXISTS(SELECT 1 FROM media_sources s WHERE s.versionId=p.versionId AND s.available=1)
            AND NOT EXISTS(SELECT 1 FROM playback_positions other WHERE other.updatedMs>p.updatedMs)
        """,arrayOf<Any>(value.getString("versionId"))).use {
            it.moveToFirst() && it.getLong(0)==value.getLong("positionMs") && it.getLong(1)==value.getLong("updatedMs")
        }
        return value.takeIf { current }
    }
    fun dismissResume(id:Storage, expectedId:String) = gate.withLock {
        check(id==selected())
        clearResume(id, expectedId)
    }
    private fun clearResume(id: Storage, expectedId: String?) {
        val key = "resume_${id.name}"
        val j = journal()
        val resume = j.optJSONObject(key) ?: return
        if (expectedId != null && resume.optString("id") != expectedId) return
        j.remove(key)
        writeSyncJournal(database.openHelper.writableDatabase, j)
        summary = summarize(j)
    }
    fun setAutoPolicy(policy: AutoSyncPolicy, id:Storage): SyncStatus = runGate.withLock {
        check(id==selected())
        if (policy.foreground || policy.periodic) check(connected()) { "请先绑定当前存储" }
        SyncScheduler.save(context, policy,id)
        return status()
    }
}
