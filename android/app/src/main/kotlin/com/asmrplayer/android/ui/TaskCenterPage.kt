package com.asmrplayer.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.*
import com.asmrplayer.android.data.AndroidBackend
import kotlinx.coroutines.*

private data class TaskRow(val id:String,val title:String,val category:String,val state:String,val detail:String,
    val progress:Float?=null,val busy:Boolean=false,val action:String?=null,val run:()->Unit={})
internal val runningStates=setOf("QUEUED","DOWNLOADING","VERIFYING","RUNNING")

@UnstableApi
@Composable
internal fun TaskCenterPage(state:PlayerScreenState,model:PlayerViewModel,open:(String)->Unit,initialDownloads:Boolean=false) {
    var downloads by rememberSaveable(initialDownloads) {mutableStateOf(initialDownloads)}
    val holder=androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    BackHandler(downloads && !initialDownloads) { downloads = false }
    Column(Modifier.fillMaxSize()) {
        if (downloads) MotionTextButton({ downloads = false }, modifier = Modifier.padding(start = 12.dp)) {
            AppGlyph(Glyph.ArrowLeft, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("全部任务")
        }
        SectionMotion(downloads, Modifier.fillMaxWidth().weight(1f), order = { if (it) 1 else 0 }) { offline ->
            holder.SaveableStateProvider(offline) {
                if(offline) {
                    val data by model.online.state.collectAsStateWithLifecycle()
                    DownloadPage(data,state,model,open)
                } else TaskOverview(state,model,open) { downloads = true }
            }
        }
    }
}

private val taskFilters = linkedMapOf("all" to "全部", "active" to "进行中", "attention" to "待处理", "done" to "已完成")

private val TaskRow.icon: Glyph get() = when {
    id == "sync" -> Glyph.Refresh
    id.startsWith("scan:") -> Glyph.FolderSync
    else -> Glyph.Download
}

@UnstableApi
@Composable
private fun TaskOverview(state: PlayerScreenState, model: PlayerViewModel, open: (String) -> Unit, downloads: () -> Unit) {
    val data by model.online.state.collectAsStateWithLifecycle()
    val library by model.tools.state.collectAsStateWithLifecycle()
    val sync by model.syncStatus.collectAsStateWithLifecycle()
    val context=androidx.compose.ui.platform.LocalContext.current
    val scope=rememberCoroutineScope()
    var syncing by remember {mutableStateOf(false)}
    var filter by rememberSaveable {mutableStateOf("all")}
    val entrance = Modifier.sectionEntrance(filter, taskFilters.keys.indexOf(filter))
    val rows=mutableListOf<TaskRow>()
    sync?.takeIf {it.connected}?.let { status ->
        val running=syncing || status.phase.isNotBlank()
        rows.add(TaskRow("sync","跨设备同步","云端同步",if(running)"RUNNING" else if(status.autoError.isNotBlank())"FAILED" else if(status.lastSync>0)"COMPLETED" else "PAUSED",
            status.phase.ifBlank {status.autoError.ifBlank {"${status.records} 条记录 · ${status.pending} 条待匹配"}},busy=running,
            action=if(running)null else if(status.autoError.isNotBlank())"重试" else "立即同步",run={
                syncing=true
                scope.launch {try {withContext(Dispatchers.IO){AndroidBackend.get(context).sync.sync(status.provider)}}
                    catch(e:CancellationException){throw e}catch(e:Exception){model.showError(e.message ?: "同步未完成")}
                    finally{syncing=false}}
            }))
    }
    library.scans.forEach { (id,scan) ->
        rows.add(TaskRow("scan:$id",library.roots.find{it.id==id}?.title ?: "作品目录","目录扫描",
            if(scan.running)"RUNNING" else if(scan.error!=null)"FAILED" else "COMPLETED",
            scan.error ?: "已读取 ${scan.documents} 个文件",action=if(scan.running)"停止" else "重新扫描",
            run={if(scan.running)model.tools.cancelScan(id) else model.tools.scan(id)}))
    }
    data.tasks.forEach { task ->
        val asset=data.assets[task.assetId]
        val work=state.lookup.forVersion(task.versionId) ?: state.lookup.byId[asset?.workId]
        val version=work?.versions?.find {it.id==task.versionId}
        val hidden=state.privateMetadata || work?.let{!visibleRating(it.rating,state)}==true
        rows.add(TaskRow(task.id,if(hidden)"内容已隐藏" else version?.title ?: asset?.relativePath?.substringAfterLast('/') ?: "下载文件",
            if(hidden)"下载" else work?.title?.let{"下载 · $it"} ?: "下载",task.state,
            "${byteSize(task.downloadedBytes)} / ${byteSize(task.totalBytes)}" + (task.errorCode?.let { " · ${downloadError(it)}" } ?: ""),
            task.totalBytes?.takeIf{it>0}?.let{(task.downloadedBytes.toFloat()/it).coerceIn(0f,1f)},task.id in data.taskBusy,
            when (task.state) {
                "QUEUED", "DOWNLOADING", "VERIFYING" -> "暂停下载"
                "PAUSED", "FAILED" -> downloadResumeLabel(task.state, task.errorCode)
                else -> null
            },
            run={model.online.taskAction(task.id,if(task.state in runningStates)"pause" else "resume")}))
    }
    val shown=rows.filter {when(filter){"active"->it.state in runningStates;"attention"->it.state in setOf("FAILED","PAUSED");"done"->it.state=="COMPLETED";else->true}}
        .sortedBy { if(it.state in runningStates)0 else if(it.state=="FAILED")1 else 2 }
    val active = shown.firstOrNull { it.state in runningStates }
    val recent = shown.filterNot { it.id == active?.id }
    val running = rows.count { it.state in runningStates }
    var expanded by rememberSaveable(filter) { mutableStateOf<String?>(null) }
    LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(), contentPadding = PageSpace.padding) {
        item {
            PreferenceSegments(taskFilters.keys.toList(), filter, taskFilters::getValue) { filter = it }
            Spacer(Modifier.height(16.dp))
        }
        sync?.let { if (it.resume != null) item { SyncResumeCard(it,model) } }
        if (!data.tasksReady || !library.rootsReady) item { LoadingRing() }
        data.tasksError?.let { error -> item {
            MaintenanceStatus(error, error = true)
            MotionTextButton(model.online::observeTasks) { Text("重新读取下载") }
        } }
        if (shown.isEmpty() && data.tasksReady) sectionItem(entrance) {
            EmptyContent("此分类暂无任务", "任务会在开始后显示于这里。", Glyph.Download)
        }
        if (active != null) sectionItem(entrance, key = active.id) {
            val download = active.icon == Glyph.Download
            val label = if (download) "离线下载" else active.category
            SettingsHero(active.icon, "$label · $running 项进行中", active.title, active.detail) {
                if (active.progress != null) LinearProgressIndicator(progress = { active.progress },
                    modifier = Modifier.fillMaxWidth().height(6.dp), drawStopIndicator = {})
                else LoadingRing()
                SettingsActions { mod ->
                    active.action?.let { action ->
                        SettingsAction(action, mod, if (download) Glyph.Pause else Glyph.Close, ActionTone.Accent, !active.busy, active.run)
                    }
                    if (download) SettingsAction("下载明细", mod, Glyph.ListChecks, ActionTone.Neutral, click = downloads)
                    else if (active.id == "sync") SettingsAction("同步明细", mod, Glyph.Refresh, ActionTone.Neutral) { open("sync") }
                }
            }
        }
        if (recent.isNotEmpty()) item {
            Text("最近任务", Modifier.padding(start = 10.dp, top = if (active == null) 4.dp else 20.dp, bottom = 8.dp),
                style = MaterialTheme.typography.labelLarge, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
        }
        itemsIndexed(recent, key = { _, row -> row.id }) { index, row ->
            val top = if (index == 0) 20.dp else 0.dp
            val bottom = if (index == recent.lastIndex) 20.dp else 0.dp
            val show = expanded == row.id
            val paused = row.state == "PAUSED" || row.state == "FAILED"
            val status = when {
                row.state == "RUNNING" -> "进行中"
                row.state == "FAILED" -> "未完成"
                else -> downloadLabel(row.state)
            }
            Surface(modifier = entrance, shape = RoundedCornerShape(top, top, bottom, bottom), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column {
                    if (index > 0) PreferenceLine(inset = true)
                    SettingsRow(row.icon, row.title, status, if (show || paused) "${row.category} · ${row.detail}" else row.detail,
                        warning = row.state == "FAILED", arrow = !show) {
                        if (row.action == null && row.icon == Glyph.Download) downloads()
                        else expanded = if (show) null else row.id
                    }
                    if (row.state in runningStates) {
                        if (row.progress != null) LinearProgressIndicator(progress = { row.progress }, modifier = Modifier.fillMaxWidth())
                        else LoadingRing()
                    }
                    if (show || paused) row.action?.let { action ->
                        SettingsPanelAction(action, row.icon, ActionTone.Accent, !row.busy, row.run)
                    }
                }
            }
        }
        item {
            Spacer(Modifier.height(16.dp))
            PreferenceSection("任务管理") {
                PreferenceLink(Glyph.HardDrive, "管理下载文件", "离线下载", go = downloads)
                PreferenceLine(inset = true)
                val label = sync?.takeIf { it.connected }?.let { syncTime(it.lastSync) } ?: "未连接"
                PreferenceLink(Glyph.Refresh, "跨设备同步", label) { open("sync") }
            }
            Spacer(Modifier.height(12.dp))
            SettingsNote("扫描、下载和跨设备同步的状态会在这里更新。", Glyph.ListChecks)
        }
    }
}
