package com.asmrplayer.android.sync

import android.content.Context
import com.asmrplayer.android.data.LibraryDatabase
import org.json.JSONObject
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class SyncConflict(val key: String, val choices: List<JSONObject>, val label: String)
enum class ConflictMode { ASK, MANUAL, AUTOMATIC }

private fun modeKey(id: Storage) = "conflictMode_${id.name}"
private fun promptKey(id: Storage) = "conflictPrompt_${id.name}"
private fun JSONObject.mode(id: Storage) = ConflictMode.entries.firstOrNull {
    it.name == optString(modeKey(id))
} ?: ConflictMode.ASK

data class SyncStatus(val provider:Storage, val configured:Boolean, val connected: Boolean, val records: Int, val pending: Int, val conflicts: List<SyncConflict>, val lastSync: Long,
    val autoPolicy: AutoSyncPolicy, val autoError: String, val metadataPending:Int=0, val metadataError:String="", val details:JSONObject=JSONObject(), val resume:JSONObject?=null, val phase:String="", val accountLabel:String?=null,
    val conflictMode: ConflictMode = ConflictMode.ASK, val conflictPrompt: String? = null)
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
    private val supabase = SupabaseProvider(context)
    private var watch: SupabaseProvider.Watch? = null
    private val providers = mapOf(Storage.GITHUB to GitHubGistProvider(context), Storage.ONEDRIVE to OneDriveProvider(context), Storage.WEBDAV to WebDavProvider(context), Storage.SUPABASE to supabase)
    private fun selected() = SyncScheduler.selected(context)
    private fun provider(id:Storage) = providers.getValue(id)
    internal fun authorizationRequest(id:Storage) = requireNotNull(provider(id).authorizationRequest())
    fun select(id:Storage) = runGate.withLock {
        SyncScheduler.select(context,id)
        watch = null
        status()
    }
    private val gate = ReentrantLock()
    private val runGate = ReentrantLock()
    private var bindingGeneration = 0L
    private var clearRequested = false

    internal fun resetPlan(): ResetPlan = runGate.withLock {
        val device = gate.withLock { savedSyncDevice(database.openHelper.readableDatabase) }
        val accounts = if (device == null) emptyMap() else providers.mapValues { it.value.getStatus() }
            .filterValues { it.connected }.mapValues { it.value.label }
        ResetPlan(device, accounts, bindingGeneration)
    }

    // Hold the same lock as login and both sync paths through the hand-off
    // to Android. No queued upload may recreate a just-deleted device file.
    internal fun clearData(plan: ResetPlan?, remove: Set<Storage>, progress: (Storage?) -> Unit,
                           clearLocal: () -> Boolean) = runGate.withLock {
        check(!clearRequested)
        watch = null
        clearDeviceData(plan, remove, ::resetPlan, progress, { id, device ->
            val storage = provider(id)
            storage.deleteDeviceFile(storage.accessToken(), device)
        }, clearLocal)
        clearRequested = true
    }
    private data class JournalSummary(val header: JSONObject, val count: Int, val conflicts: List<SyncConflict>)
    private var summary: JournalSummary? = null
    fun connected() = provider(selected()).getStatus().connected
    fun logout(id:Storage) = runGate.withLock {
        check(id==selected())
        bindingGeneration++
        provider(id).logout()
        watch = null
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
        val conflicts = records.keys().asSequence().mapNotNull { key ->
            val choices = SyncProtocol.conflictChoices(key, records.getJSONArray(key))
            if (choices.isEmpty()) return@mapNotNull null
            SyncConflict(key, choices, names.optString(key.split('|')[1], "尚未匹配的内容"))
        }.toList()
        val header = JSONObject().put("pending", j.optInt("pending"))
        for (id in Storage.entries) {
            for (key in listOf(lastKey(id), "details_${id.name}", "resume_${id.name}", modeKey(id), promptKey(id))) {
                if (j.has(key)) header.put(key, j.get(key))
            }
        }
        return JournalSummary(header, records.length(), conflicts)
    }
    fun status(): SyncStatus = gate.withLock {
        val (j, count, conflicts) = currentSummary()
        val id=selected()
        val binding=provider(id).getStatus()
        SyncStatus(id,binding.configured,binding.connected, count, j.optInt("pending"), conflicts, j.optLong(lastKey(id)), SyncScheduler.policy(context,id), SyncScheduler.error(context,id),sourceInfo.pending(),sourceInfo.error(),j.optJSONObject("details_${id.name}") ?: JSONObject(),if(binding.connected) resumeCandidate(j,id,null) else null,phase,binding.label,
            j.mode(id), (j.opt(promptKey(id)) as? String)?.takeIf { conflicts.isNotEmpty() })
    }
    private fun lastKey(id:Storage) = "lastSync_${id.name}"
    private fun exchange(remote: JSONObject? = null, resolution: ((JSONObject) -> Unit)? = null, synced: Storage? = null): Pair<String, JSONObject> = gate.withLock {
        val j = journal(); val cache = j.optJSONObject("cache") ?: JSONObject()
        var changed = false
        val catalog = SyncCatalog.load(context, database, cache, j.optJSONObject("aliases"))
        database.runInTransaction {
            val db = database.openHelper.writableDatabase
            catalog.useVerifiedKeys(j.getJSONObject("doc"))
            DailySync.capture(db,j.getJSONObject("doc"),j.getString("device"),catalog)
            val before = catalog.snapshot(db)
            SyncProtocol.capture(j, before, catalog.targets)
            val records=j.getJSONObject("doc").getJSONObject("records")
            for(key in records.keys()) if(key.startsWith("position|")) for(row in SyncProtocol.rows(records.getJSONArray(key))) {
                if(row.getString("device")==j.getString("device")) row.getJSONObject("value").put("deviceName","Android · ${android.os.Build.MODEL}".take(80))
            }
            catalog.describeLikes(db,j.getJSONObject("doc"))
            if (remote != null) {
                SyncProtocol.merge(j.getJSONObject("doc"), remote)
                changed = SyncProtocol.mergeConflicts(j, j.mode(synced ?: selected()) == ConflictMode.AUTOMATIC)
            }
            resolution?.invoke(j)
            val doc = j.getJSONObject("doc"); SyncProtocol.validate(doc)
            val selected=SyncProtocol.selected(doc)
            val base=context.getSharedPreferences("online-account",Context.MODE_PRIVATE).getString("base",null) ?: com.asmrplayer.android.online.ProviderAccount.DEFAULT_BASE
            catalog.restoreLikes(db, doc, selected, base)
            catalog.apply(db, selected, before)
            val dailyReset = DailySync.apply(db,doc,j.getString("device"),catalog)
            val targets=catalog.targets
            j.put("baseline", catalog.snapshot(db)).put("cache", cache)
            j.put("pending", SyncInsights.pendingCount(selected, targets))
            for (key in selected.keys().asSequence().filter { (it.startsWith("playlist|") || it.startsWith("worklist|")) && !selected.isNull(it) }) catalog.names[key.split('|')[1]]="歌单 · ${selected.getJSONObject(key).getString("name")}"
            j.put("names",JSONObject(catalog.names))
            if (remote != null || resolution != null) {
                val id=synced ?: this.selected()
                val key = "resume_${id.name}"
                val (details,resume)=SyncInsights.describe(doc,before,catalog,j.getString("device"),j.optJSONObject(key))
                j.put("details_${id.name}",details)
                if (resume == null) j.remove(key) else j.put(key, resume)
            }
            if (synced != null) {
                j.put(lastKey(synced), System.currentTimeMillis())
                val ask = j.mode(synced) == ConflictMode.ASK && records.keys().asSequence().any {
                    SyncProtocol.conflictChoices(it, records.getJSONArray(it)).isNotEmpty()
                }
                if (ask) j.put(promptKey(synced), java.util.UUID.randomUUID().toString())
                else j.remove(promptKey(synced))
            }
            writeSyncJournal(db, j)
            if (dailyReset) database.dailyClockEpoch.incrementAndGet()
        }
        // Publish only after commit so the next status() can skip reloading the journal.
        summary = summarize(j)
        // A pull-only update or an edit during upload can create a new revision.
        if (changed && synced != null) database.onLocalChange(com.asmrplayer.android.data.LocalChange.EDIT)
        j.getString("device") to j.getJSONObject("doc")
    }
    internal fun finishIncoming(id: Storage, incoming: JSONObject) = runGate.withLock {
        check(!clearRequested && id == selected()) { "存储方式已切换，请重试" }
        exchange(incoming, synced = id)
        Unit
    }
    fun resolve(key: String, device: String, seq: Long) = applyResolution(null) { j ->
        val records = j.getJSONObject("doc").getJSONObject("records")
        val choices = records.optJSONArray(key)?.let { SyncProtocol.conflictChoices(key, it) }
        val chosen = choices?.find { it.getString("device") == device && it.getLong("seq") == seq }
        requireNotNull(chosen) { "记录已变化，请重新同步后选择" }
        SyncProtocol.edit(j, key, chosen.get("value"))
    }
    fun decideConflicts(id: Storage, prompt: String?, mode: ConflictMode, remember: Boolean): SyncStatus {
        fun update(j: JSONObject) {
            val current = j.opt(promptKey(id)) as? String
            check(current == prompt && (prompt != null || mode == ConflictMode.ASK)) {
                "同步结果已更新，请查看最新冲突"
            }
            j.put(modeKey(id), if (remember) mode.name else ConflictMode.ASK.name)
            j.remove(promptKey(id))
        }
        if (mode == ConflictMode.AUTOMATIC) return applyResolution(id) { j ->
            update(j)
            SyncProtocol.mergeAllConflicts(j)
        }
        return runGate.withLock {
            check(id == selected() && !clearRequested) { "存储方式已切换，请重试" }
            gate.withLock {
                val j = journal()
                update(j)
                writeSyncJournal(database.openHelper.writableDatabase, j)
                summary = summarize(j)
            }
            status()
        }
    }

    // Allocate and commit revisions before sending them, also on WebDAV retries.
    private fun prepareUpload(id: Storage, doc: JSONObject) {
        val automatic = gate.withLock { currentSummary().header.mode(id) == ConflictMode.AUTOMATIC }
        val records = doc.getJSONObject("records")
        if (records.keys().asSequence().none { key ->
            (automatic || key.startsWith("playlist|") || key.startsWith("worklist|")) &&
                SyncProtocol.conflictChoices(key, records.getJSONArray(key)).isNotEmpty()
        }) return
        val result = exchange(doc).second
        for (key in result.keys()) doc.put(key, result.get(key))
        result.optJSONObject("daily")?.let { doc.put("daily", it) }
    }

    private fun applyResolution(expected: Storage?, resolution: (JSONObject) -> Unit): SyncStatus {
        check(runGate.tryLock()) { "同步正在进行" }
        return try {
            check(!clearRequested) { "正在清除应用数据" }
            check(expected == null || expected == selected()) { "存储方式已切换，请重试" }
            exchange(resolution = resolution)
            database.onLocalChange(com.asmrplayer.android.data.LocalChange.EDIT)
            status()
        } finally { runGate.unlock() }
    }
    fun sync(id:Storage = selected()): SyncStatus = runSync(id,null)
    internal fun syncAutomatically(id: Storage, batch: Long, periodic: Boolean) = runGate.withLock {
        // Another run may have uploaded this batch while the worker was waiting.
        if (!clearRequested && SyncScheduler.shouldRun(context, id, batch, periodic) && connected()) {
            runSyncLocked(id, null, edit = batch > 0)
        }
    }

    // Timestamp checks never block an edit, consume an outgoing batch, or
    // write a snapshot just because another device changed.
    internal fun receiveSupabase() {
        val id = Storage.SUPABASE
        if (!runGate.tryLock()) return
        val current = try {
            if (clearRequested || selected() != id || !SyncScheduler.policy(context, id).periodic || !connected()) return
            watch?.takeIf { it.valid() } ?: run {
                val device = watch?.device ?: gate.withLock { journal().getString("device") }
                SupabaseProvider.Watch(supabase.accessToken(), device, watch?.versions.orEmpty()).also { watch = it }
            }
        } finally { runGate.unlock() }
        val incoming = SyncProtocol.empty()
        val next = supabase.changes(current, incoming) ?: return
        if (!runGate.tryLock()) return
        try {
            if (watch !== current || selected() != id || !SyncScheduler.policy(context, id).periodic) return
            finishIncoming(id, incoming)
            watch = next
            sourceInfo.schedule()
        } finally { runGate.unlock() }
    }
    internal fun syncAuthorized(id:Storage,input:LoginInput): SyncStatus = runSync(id,input)
    private fun runSync(id:Storage,input:LoginInput?): SyncStatus {
        check(runGate.tryLock()) { "同步正在进行" }
        return try { runSyncLocked(id, input) } finally { runGate.unlock() }
    }
    private fun runSyncLocked(id:Storage,input:LoginInput?, edit: Boolean = false): SyncStatus {
        check(!clearRequested) { "正在清除应用数据" }
        try {
            check(id==selected()) { "存储方式已切换，请重试" }
            SyncScheduler.confirm(context,id)
            val provider=provider(id)
            val batch = SyncScheduler.attempted(context,id)
            phase="正在读取凭据"
            if (input != null) {
                bindingGeneration++
                watch = null
            }
            val previous = watch?.takeIf { edit && id == Storage.SUPABASE && it.valid() }
            val token = previous?.token ?: if(input==null) provider.accessToken() else {
                provider.login(input).also { SyncScheduler.onLogin(context,id) }
            }
            phase="正在整理本机数据"
            val (device, merged) = exchange()
            phase="正在上传与拉取"
            val next = if (id == Storage.SUPABASE && SyncScheduler.policy(context, id).periodic) {
                val observed = if (previous != null && previous.device == device) {
                    supabase.changes(previous, merged) ?: previous
                } else supabase.download(token, device, merged)
                prepareUpload(id, merged)
                supabase.uploadSyncData(token, device, merged, null)
                observed
            } else {
                provider.exchangeSyncData(token,device,merged) { prepareUpload(id, it) }
                null
            }
            phase="正在应用同步数据"
            finishIncoming(id, merged)
            watch = next
            SyncScheduler.result(context,true,id,batch)
            sourceInfo.schedule()
            phase=""
            return status()
        } catch(e:Exception) {
            watch = null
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
        if (expectedId != null && j.optJSONObject(key)?.optString("id") != expectedId) return
        if (expectedId == null) {
            j.remove(modeKey(id))
            j.remove(promptKey(id))
        }
        j.remove(key)
        writeSyncJournal(database.openHelper.writableDatabase, j)
        summary = summarize(j)
    }
    fun setAutoPolicy(policy: AutoSyncPolicy, id:Storage): SyncStatus = runGate.withLock {
        check(id==selected())
        if (policy.foreground || policy.periodic) check(connected()) { "请先绑定当前存储" }
        SyncScheduler.save(context, policy,id)
        if (!policy.periodic) watch = null
        return status()
    }
}
