package com.asmrplayer.android.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.*
import com.asmrplayer.android.backup.ImportPolicy
import com.asmrplayer.android.library.ReauthorizationItem
import com.asmrplayer.android.update.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun storageBytes(value: Long): String = when {
    value >= 1024L * 1024 * 1024 -> "%.2f GiB".format(value / (1024.0 * 1024 * 1024))
    value >= 1024L * 1024 -> "%.1f MiB".format(value / (1024.0 * 1024))
    value >= 1024 -> "%.1f KiB".format(value / 1024.0)
    else -> "$value B"
}

@Composable
private fun MaintenanceFeedback(state: MaintenanceState) {
    if (state.busy) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LoadingRing(); MaintenanceHint("正在处理，请稍候…")
    }
    
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackupPage(tools: MaintenanceTools, chooseDirectory: (String?) -> Unit) {
    val state by tools.state.collectAsStateWithLifecycle()
    var policy by rememberSaveable { mutableStateOf(ImportPolicy.KEEP_EXISTING) }
    var confirmImport by remember { mutableStateOf(false) }
    var missingFiles by remember { mutableStateOf(false) }
    var allowMissing by remember(state.rootPreview) { mutableStateOf(false) }
    var pendingFile by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingKind by rememberSaveable { mutableStateOf("") }
    var showFiles by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri -> uri?.let(tools::export) }
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) { policy = ImportPolicy.KEEP_EXISTING; tools.prepare(uri) } }
    val relink = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = pendingFile
        if (uri != null && id != null) tools.relink(ReauthorizationItem(id, pendingKind, ""), uri)
        pendingFile = null
    }
    LaunchedEffect(Unit) { tools.refreshRelinks() }
    BackHandler(state.preview != null && !state.busy) { tools.cancelImport() }
    BackHandler(state.rootPreview != null && !state.busy) { tools.cancelRoot() }
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        LazyColumn(Modifier.weight(1f), contentPadding = PageSpace.padding, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (state.busy) item {
                MaintenanceFeedback(state)
                if (state.busy) MotionTextButton(tools::cancel) { Text("取消当前操作") }
            }
            if (state.preview == null && state.rootPreview == null) item {
                SettingsHero(Glyph.ArchiveRestore, "本机资料包", "备份收听资料",
                    "导出作品、喜欢、进度和标记，方便换机时恢复。") {
                    SettingsAction("导出资料包", icon = Glyph.Upload, enabled = !state.busy) { export.launch("ASMR-library.json") }
                }
                Spacer(Modifier.height(14.dp))
                PreferenceSection("恢复资料包") {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        MaintenanceHint("先查看资料包内容，再选择如何处理重复记录。确认前不会写入。")
                        SettingsAction("选择文件并预览", icon = Glyph.Folder, tone = ActionTone.Accent, enabled = !state.busy) {
                            importPicker.launch(arrayOf("application/json", "application/octet-stream", "text/plain"))
                        }
                    }
                }
            }
            state.preview?.let { preview ->
                item {
                    val date = java.util.Date(preview.createdMs)
                    val day = java.text.SimpleDateFormat("M 月 d 日", java.util.Locale.CHINA).format(date)
                    val time = java.text.SimpleDateFormat("yyyy 年 M 月 d 日 HH:mm", java.util.Locale.CHINA).format(date)
                    SettingsHero(Glyph.Archive, "资料包预览 · v${preview.version}", "收听资料 · $day", "导出于 $time") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(Triple("works", "部", "作品"), Triple("track_versions", "个", "音轨版本"),
                                Triple("bookmarks", "条", "标记")).forEach { (key, unit, label) ->
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    val count = java.text.NumberFormat.getIntegerInstance(java.util.Locale.CHINA).format(preview.counts[key] ?: 0)
                                    Text("$count $unit", style = MaterialTheme.typography.titleMedium, fontSize = 19.sp)
                                    MaintenanceHint(label)
                                }
                            }
                        }
                    }
                }
                item {
                    PreferenceSection("重复记录", "${preview.existingRecords} 条重合") {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            PreferenceSegments(ImportPolicy.entries, policy,
                                { if (it == ImportPolicy.KEEP_EXISTING) "保留本机资料" else "使用资料包记录" }, enabled = !state.busy) { policy = it }
                            MaintenanceHint(if (policy == ImportPolicy.KEEP_EXISTING) "保留本机的喜欢、进度与标记，只补入缺少的记录。"
                                else "用资料包覆盖同标识的喜欢、进度和标记等资料，保留文件来源绑定。")
                        }
                    }
                }
                item {
                    PreferenceSection("恢复后") {
                        SettingsRow(Glyph.Queue, "当前播放队列", "保持不变")
                        PreferenceLine(inset = true)
                        SettingsRow(Glyph.Folder, "媒体文件", "换机后需重新授权")
                    }
                }
                item { SettingsNote("资料包不含音频和图片。换机后需另行复制媒体文件，再重新授权。", panel = true) }
            }
            state.rootPreview?.let { preview -> item {
                MaintenanceCard("确认新的目录位置") {
                    Text(preview.directoryTitle, style = MaterialTheme.typography.titleSmall)
                    MaintenanceValue("匹配原音频", "${preview.matchedAudio} 个")
                    MaintenanceValue("缺失音频", "${preview.missingPaths.size} 个")
                    MaintenanceValue("新增音频", "${preview.newAudio} 个")
                    if (preview.missingPaths.isNotEmpty()) {
                        MotionTextButton({ missingFiles = true }) { Text("查看缺失文件") }
                        ToggleRow("允许部分文件缺失", "缺失文件保留记录，播放前仍需恢复来源。", allowMissing, !state.busy) { allowMissing = it }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MotionButton({ tools.confirmRoot(allowMissing) }, enabled = !state.busy && (preview.missingPaths.isEmpty() || allowMissing)) { Text("确认重新授权") }
                        MotionTextButton(tools::cancelRoot, enabled = !state.busy) { Text("取消预览") }
                    }
                }
            } }
            if (state.preview == null && state.rootPreview == null) {
                item {
                    PreferenceSection("媒体授权", when {
                        !state.relinksReady -> "正在检查"
                        state.relinks.isEmpty() -> "授权正常"
                        else -> "需要检查"
                    }) {
                        for (files in listOf(false, true)) {
                            if (files) PreferenceLine(inset = true)
                            val entries = state.relinks.filter { (it.kind != "directory") == files }
                            val first = entries.firstOrNull()
                            val title = if (files) "音频与字幕文件" else "作品目录"
                            val value = when {
                                !state.relinksReady -> "—"
                                first == null -> "授权正常"
                                else -> "${entries.size} 项待授权"
                            }
                            val action: (() -> Unit)? = if (first == null) null else ({ showFiles = files })
                            SettingsRow(if (files) Glyph.FileAudio else Glyph.Folder, title, value,
                                first?.title?.take(60), warning = first != null, enabled = !state.busy, onClick = action)
                        }
                    }
                }
                item {
                    SettingsNote("资料包是明文 JSON，含作品名称和收听记录。不含音频、图片、账号凭据和系统授权。换机时请另行复制媒体文件。", Glyph.ShieldCheck, panel = true)
                    MotionTextButton(tools::refreshRelinks, modifier = Modifier.fillMaxWidth(), enabled = !state.busy) { Text("重新检查授权") }
                }
            }
        }
        if (state.preview != null) Box(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            SettingsActions { mod ->
                SettingsAction("取消预览", tone = ActionTone.Neutral, modifier = mod, enabled = !state.busy, click = tools::cancelImport)
                SettingsAction("确认恢复", modifier = mod, enabled = !state.busy) { confirmImport = true }
            }
        }
    }
    showFiles?.let { files ->
        PlayerAlertDialog(onDismissRequest = { showFiles = null }, title = { Text(if (files) "音频与字幕文件" else "作品目录") }, text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(state.relinks.filter { (it.kind != "directory") == files }, key = { "${it.kind}:${it.id}" }) { entry ->
                    SettingsRow(when (entry.kind) {
                        "directory" -> Glyph.Folder
                        "audio" -> Glyph.FileAudio
                        else -> Glyph.Captions
                    }, entry.title, detail = if (files) "重新选择文件" else "重新选择目录", enabled = !state.busy) {
                        showFiles = null
                        if (entry.kind == "directory") chooseDirectory(entry.id)
                        else {
                            pendingFile = entry.id
                            pendingKind = entry.kind
                            relink.launch(if (entry.kind == "audio") arrayOf("audio/*") else arrayOf("*/*"))
                        }
                    }
                }
            }
        }, confirmButton = { MotionTextButton({ showFiles = null }) { Text("关闭") } })
    }
    if (missingFiles && state.rootPreview != null) PlayerAlertDialog(onDismissRequest = { missingFiles = false }, title = { Text("缺失文件") },
        text = { LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(state.rootPreview!!.missingPaths) { Text(it, style = MaterialTheme.typography.bodyMedium) }
        } }, confirmButton = { MotionTextButton({ missingFiles = false }) { Text("关闭") } })
    if (confirmImport) state.preview?.let { preview ->
        val detail = if (policy == ImportPolicy.REPLACE_USER_DATA)
            "将覆盖 ${preview.existingRecords} 条同标识记录的用户资料。建议先导出当前资料作为备份。"
        else "将保留本机 ${preview.existingRecords} 条重复记录，补入资料包中的新记录。"
        SettingsConfirm(Glyph.ArchiveRestore, "恢复资料到本机？", detail + "当前播放队列保持不变，换机后需重新授权媒体文件。",
            "确认恢复", { confirmImport = false }, !state.busy) {
            confirmImport = false
            tools.applyImport(policy)
        }
    }
}

@Composable
internal fun StoragePage(tools: MaintenanceTools, downloads: () -> Unit) {
    val context = LocalContext.current
    val state by tools.state.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { tools.refreshStorage() }
    val usage = state.storage
    val used = usage?.let { it.downloadBytes + it.cacheBytes }
    val covers = usage?.coverCacheBytes
    LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PageSpace.padding, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Box {
                SettingsHero(Glyph.HardDrive, "本机占用", used?.let(::storageBytes) ?: "—",
                    "应用专用空间" + (usage?.let { " · 设备可用 ${storageBytes(it.freeBytes)}" } ?: ""), largeTitle = true) {
                    LinearProgressIndicator(
                        progress = { if (usage != null && used != null && used > 0) usage.downloadBytes.toFloat() / used else 0f },
                        modifier = Modifier.fillMaxWidth().height(10.dp),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = if (used == null || used == 0L) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.tertiary,
                        drawStopIndicator = {})
                }
                Box(Modifier.align(Alignment.TopEnd).padding(4.dp)) {
                    GlyphButton(Glyph.Refresh, "刷新", tools::refreshStorage, !state.busy)
                }
            }
        }
        if (state.busy) item { MaintenanceFeedback(state) }
        item {
            val audio = usage?.bytesFor("audio")
            val attachments = usage?.let { it.bytesFor("subtitle") + it.bytesFor("image") }
            PreferenceSection("下载文件", usage?.let { storageBytes(it.downloadBytes) + " · 含未完成下载" } ?: "—") {
                SettingsRow(Glyph.FileAudio, "音频", audio?.let(::storageBytes) ?: "—")
                PreferenceLine(inset = true)
                SettingsRow(Glyph.FileImage, "字幕与图片附件", attachments?.let(::storageBytes) ?: "—")
                if (usage != null) {
                    val other = usage.downloadBytes - (audio ?: 0L) - (attachments ?: 0L)
                    if (other > 0) {
                        PreferenceLine(inset = true)
                        SettingsRow(Glyph.Folder, "其他文件", storageBytes(other))
                    }
                    if (usage.partialBytes > 0) {
                        PreferenceLine(inset = true)
                        SettingsRow(Glyph.Download, "其中未完成", storageBytes(usage.partialBytes))
                    }
                }
                SettingsPanelAction("管理下载文件", Glyph.Download, ActionTone.Accent, click = downloads)
            }
        }
        item {
            PreferenceSection("媒体缓存", usage?.let { storageBytes(it.cacheBytes) } ?: "—") {
                SettingsRow(Glyph.Radio, "在线播放", usage?.let { storageBytes(it.playbackBytes) } ?: "—")
                PreferenceLine(inset = true)
                SettingsRow(Glyph.Audio, "响度分析", usage?.let { storageBytes(it.loudnessBytes) } ?: "—")
                PreferenceLine(inset = true)
                SettingsRow(Glyph.FileImage, "作品封面", covers?.let(::storageBytes) ?: "—")
                SettingsPanelAction("清理封面缓存", Glyph.Trash, ActionTone.Neutral, enabled = !state.busy && (covers ?: 0) > 0) { confirm = true }
            }
            Spacer(Modifier.height(10.dp))
            SettingsNote("仅清理封面，保留下载文件和收听记录。", null)
        }
        item {
            PreferenceSection("应用数据") {
                SettingsRow(Glyph.Trash, "清除应用数据", warning = true, enabled = !state.busy,
                    detail = "重置本机播放器，可选择是否删除本机的云端同步文件。") {
                    context.startActivity(android.content.Intent(context, ManageSpaceActivity::class.java))
                }
            }
        }
    }
    if (confirm && covers != null) SettingsConfirm(Glyph.Trash, "清理 ${storageBytes(covers)} 封面缓存？",
        "仅移除已缓存的封面。音频、字幕、下载的图片附件和收听记录都会保留。", "清理缓存", { confirm = false }, !state.busy && covers > 0) {
        confirm = false
        tools.clearCovers()
    }
}

@UnstableApi
@Composable
internal fun UpdatePage(model: PlayerViewModel, confirmInstallOnOpen: Boolean = false) {
    val tools = model.maintenance
    val data by tools.state.collectAsStateWithLifecycle()
    val update by tools.update.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var preparing by remember { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf(confirmInstallOnOpen && update.phase == UpdatePhase.READY) }
    var launched by rememberSaveable { mutableStateOf("") }
    val installer = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        tools.notice(if (launched == "permission") {
            if (Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()) "安装来源已允许，请再次点击安装更新。" else "尚未允许此来源安装，请授权后重试。"
        } else "已返回应用。系统未完成安装时，可再次点击安装更新。")
        launched = ""
    }
    val busy = update.phase in setOf(UpdatePhase.CHECKING, UpdatePhase.QUEUED, UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING)
    LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PageSpace.padding, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (data.busy) item { MaintenanceFeedback(data) }
        item {
            val status = when (update.phase) {
                UpdatePhase.IDLE -> "尚未检查更新。"
                UpdatePhase.CHECKING -> "正在检查更新…"
                UpdatePhase.UP_TO_DATE -> "暂无适用于此设备的新版本。"
                UpdatePhase.AVAILABLE -> "可下载新版本。"
                UpdatePhase.QUEUED -> "等待网络与系统调度…"
                UpdatePhase.DOWNLOADING -> "正在下载 · ${storageBytes(update.downloadedBytes)} / ${storageBytes(update.release?.size ?: 0)}"
                UpdatePhase.VERIFYING -> "正在校验安装包…"
                UpdatePhase.READY -> "已下载新版本，等待你确认安装。"
                UpdatePhase.ERROR -> "更新未完成，请重试。"
            }
            if (update.phase == UpdatePhase.READY) {
                SettingsHero(Glyph.Dot, "当前版本", BuildConfig.VERSION_NAME, status)
            } else SettingsHero(Glyph.Dot, "当前版本", BuildConfig.VERSION_NAME, status) {
                if (busy || preparing) LoadingRing()
                if (update.phase in setOf(UpdatePhase.QUEUED, UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING)) {
                    SettingsAction("取消下载", icon = Glyph.Close, tone = ActionTone.Neutral, click = tools::cancelUpdate)
                } else SettingsAction("检查更新", icon = Glyph.Refresh, tone = ActionTone.Accent,
                    enabled = !busy && !data.busy && !preparing, click = tools::checkUpdate)
            }
        }
        if (update.phase == UpdatePhase.ERROR) update.error?.let { error ->
            item { SettingsNote(error, Glyph.Warning, error = true) }
        }
        update.release?.let { release ->
            item {
                val ready = update.phase == UpdatePhase.READY
                PreferenceSection("可用更新") {
                    SettingsRow(Glyph.CircleArrowUp, "版本 ${release.version}", if (ready) "已校验" else "",
                        "安装包 · ${storageBytes(release.size)}", accent = true)
                    if (update.phase in setOf(UpdatePhase.AVAILABLE, UpdatePhase.ERROR)) {
                        SettingsPanelAction("下载更新", Glyph.Download, ActionTone.Primary, !data.busy && !preparing, tools::downloadUpdate)
                    }
                    if (ready) SettingsPanelAction("安装更新", Glyph.Download, ActionTone.Primary, !preparing && !data.busy) { confirm = true }
                    if (release.notes.isNotBlank()) {
                        var expanded by rememberSaveable(release.version) { mutableStateOf(false) }
                        SettingsRow(Glyph.Book, "更新日志", if (expanded) "收起" else "",
                            arrow = !expanded) { expanded = !expanded }
                        MotionReveal(expanded) {
                            Box(Modifier.padding(horizontal = 16.dp)) { UpdateReleaseLog(release.notes) }
                        }
                    }
                    MotionTextButton({ tools.skipUpdate(if (update.skippedVersion == release.version) null else release.version) },
                        modifier = Modifier.fillMaxWidth(), enabled = !preparing) {
                        Text(if (update.skippedVersion == release.version) "恢复此版本提醒" else "不再提醒此版本")
                    }
                }
                if (ready) {
                    Spacer(Modifier.height(14.dp))
                    SettingsNote("安装前会暂停播放，保存会话和资料，再由系统确认安装。", Glyph.ShieldCheck)
                }
            }
        }
        if (update.release == null && update.skippedVersion != null) item {
            MotionTextButton({ tools.skipUpdate(null) }) { Text("恢复版本 ${update.skippedVersion} 的提醒") }
        }
        item {
            PreferenceSection("检查频率") {
                SettingsToggle("自动检查更新", update.autoCheck,
                    "启动时和之后约每 24 小时检查一次，具体时间由系统安排。", change = tools::autoCheck)
            }
        }
    }
    if (confirm && update.phase == UpdatePhase.READY) SettingsConfirm(Glyph.ShieldCheck, "安装更新？",
        "将暂停播放并保存会话和资料。系统可能先要求你允许此来源安装应用。", "继续安装", { confirm = false },
        enabled = !preparing && !data.busy) {
        confirm = false
        preparing = true
        scope.launch {
            try {
                val action = model.prepareUpdate()
                when (action) {
                    is UpdateInstallAction.PermissionRequired -> { launched = "permission"; installer.launch(action.intent) }
                    is UpdateInstallAction.Installer -> { launched = "installer"; installer.launch(action.intent) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { tools.fail("无法打开安装入口，请检查系统授权或重新下载更新后重试。") }
            finally { preparing = false }
        }
    }
}
