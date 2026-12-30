package com.asmrplayer.android.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.PlayerViewModel
import com.asmrplayer.android.data.AndroidBackend
import com.asmrplayer.android.sync.*
import kotlinx.coroutines.*
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@UnstableApi
@Composable
internal fun SyncConflictHost(model: PlayerViewModel, openManual: () -> Unit) {
    val state by model.syncStatus.collectAsState()
    val info = state ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    SyncConflictPrompt(info, !busy) { mode, rememberChoice ->
        if (busy) return@SyncConflictPrompt
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    AndroidBackend.get(context).sync.decideConflicts(info.provider, info.conflictPrompt, mode, rememberChoice)
                }
                model.publishSyncStatus(result)
                if (mode == ConflictMode.MANUAL) openManual()
                if (mode == ConflictMode.AUTOMATIC) model.feedback("已处理全部同步冲突")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { model.feedback(e.message ?: "处理冲突失败，请重试") }
            finally { busy = false }
        }
    }
}

@Composable
internal fun SyncConflictPrompt(info: SyncStatus, enabled: Boolean, decide: (ConflictMode, Boolean) -> Unit) {
    val prompt = info.conflictPrompt ?: return
    if (!info.connected || info.conflictMode != ConflictMode.ASK || info.conflicts.isEmpty()) return
    val ready = enabled && info.phase.isBlank()
    var rememberChoice by rememberSaveable(prompt) { mutableStateOf(true) }
    val count = NumberFormat.getIntegerInstance(Locale.CHINA).format(info.conflicts.size)
    PlayerAlertDialog(
        onDismissRequest = { if (ready) decide(ConflictMode.ASK, false) },
        title = { Text("有 $count 项修改需要选择") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("其余内容已合并。手动处理可逐项选择保留哪个版本。")
                Text("自动处理会一次解决全部冲突，优先保留收藏、喜欢和未删除的内容。歌单合并去重，顺序、名称和备注沿用当前有效版本。")
                Row(Modifier.fillMaxWidth().toggleable(rememberChoice, enabled = ready, role = Role.Checkbox) {
                    rememberChoice = it
                }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = rememberChoice, onCheckedChange = null, enabled = ready)
                    Text("记住我的选择", Modifier.padding(start = 10.dp))
                }
                Text("仅对本机的 ${info.provider.title} 生效，可在自动同步中恢复询问。", style = MaterialTheme.typography.bodySmall)
            }
        },
        dismissButton = {
            TextButton(enabled = ready, onClick = { decide(ConflictMode.MANUAL, rememberChoice) }) { Text("手动处理") }
        },
        confirmButton = {
            Button(enabled = ready, onClick = { decide(ConflictMode.AUTOMATIC, rememberChoice) }) { Text("自动处理") }
        },
    )
}

@UnstableApi
@Composable
internal fun SyncPage(model: PlayerViewModel, back: (() -> Unit)? = null) {
    val context = LocalContext.current
    val repo = remember { AndroidBackend.get(context).sync }
    val scope = rememberCoroutineScope()
    val status by model.syncStatus.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var pendingProvider by rememberSaveable { mutableStateOf<Storage?>(null) }
    var browser by remember { mutableStateOf<AuthorizationService?>(null) }
    DisposableEffect(browser) { val service = browser; onDispose { service?.dispose() } }
    LaunchedEffect(repo) {
        try { model.publishSyncStatus(withContext(Dispatchers.IO) { repo.status() }) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { message = e.message ?: "无法读取同步状态" }
    }
    fun operate(block: suspend () -> SyncStatus) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            try { model.publishSyncStatus(withContext(Dispatchers.IO) { block() }) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: "操作失败，请重试" }
            finally { busy = false }
        }
    }

    val login = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        browser = null
        val target = pendingProvider
        pendingProvider = null
        busy = false
        val response = result.data?.let(AuthorizationResponse::fromIntent)
        if (result.resultCode == Activity.RESULT_OK && response != null && target != null) {
            operate { repo.syncAuthorized(target, LoginInput.Browser(response)) }
        } else {
            message = if (result.resultCode == Activity.RESULT_CANCELED) "已取消 OneDrive 登录" else "OneDrive 授权未成功，请重新登录"
        }
    }
    val info = status
    val id = info?.provider
    // Replace the form immediately to dispose unsubmitted credentials. Animate only the new body.
    val entrance = Modifier.sectionEntrance(id to info?.connected, id?.ordinal ?: -1)
    val enabled = !busy && info?.phase.isNullOrBlank() && pendingProvider == null
    val select: (Storage) -> Unit = { next -> if (enabled && next != id) operate { repo.select(next) } }
    Column(Modifier.fillMaxSize()) {
        if (back != null) RouteHeader(
            if (id == Storage.WEBDAV && info?.connected == false) "连接 WebDAV" else "跨设备同步",
            back, settings = true)
        Box(Modifier.weight(1f).fillMaxWidth().then(entrance)) {
            if (info == null || id == null) {
                Box(Modifier.fillMaxWidth().padding(20.dp)) {
                    if (message.isEmpty()) LoadingRing()
                    else SettingsNote(message, Glyph.Warning, error = true)
                }
            } else if (info.connected) {
                ConnectedSync(info, enabled, message, select,
                    onSync = { operate { repo.sync(id) } },
                    policy = { operate { repo.setAutoPolicy(it, id) } },
                    logout = { operate { repo.logout(id) } },
                    resolve = { key, device, seq -> operate { repo.resolve(key, device, seq) } },
                    resetChoice = { operate { repo.decideConflicts(id, null, ConflictMode.ASK, false) } },
                    resume = { if (info.resume != null) SyncResumeCard(info, model) })
            } else key(id) {
                // Leaving this composition also drops all unsubmitted credentials.
                SyncSetup(info, enabled, message, select, clearError = { message = "" },
                    connect = { input -> operate { repo.syncAuthorized(id, input) } },
                    oneDrive = {
                        pendingProvider = id
                        message = ""
                        try {
                            val service = StorageOAuth.browser(context)
                            browser = service
                            login.launch(service.getAuthorizationRequestIntent(repo.authorizationRequest(id)))
                        } catch (_: Exception) {
                            browser = null
                            pendingProvider = null
                            message = "请安装支持 Custom Tabs 的浏览器后重试"
                        }
                    })
            }
        }
    }
}

internal fun syncTime(last: Long): String {
    if (last <= 0L) return "尚未同步"
    val elapsed = (System.currentTimeMillis() - last).coerceAtLeast(0)
    return when {
        elapsed < 60_000 -> "刚刚"
        elapsed < 3_600_000 -> "${elapsed / 60_000} 分钟前"
        elapsed < 86_400_000 -> "${elapsed / 3_600_000} 小时前"
        else -> SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()).format(Date(last))
    }
}

@Composable
internal fun ConnectedSync(
    info: SyncStatus, enabled: Boolean, message: String,
    select: (Storage) -> Unit, onSync: () -> Unit, policy: (AutoSyncPolicy) -> Unit, logout: () -> Unit,
    resolve: (String, String, Long) -> Unit, resetChoice: () -> Unit, resume: @Composable () -> Unit,
) {
    val id = info.provider
    var details by rememberSaveable(id) { mutableStateOf(false) }
    var signingOut by rememberSaveable(id) { mutableStateOf(false) }
    val hasConflicts = info.conflicts.isNotEmpty()
    var manual by rememberSaveable(id, hasConflicts, info.conflictPrompt) {
        mutableStateOf(hasConflicts && info.conflictPrompt == null)
    }
    val conflictCount = NumberFormat.getIntegerInstance(Locale.CHINA).format(info.conflicts.size)
    val count = NumberFormat.getIntegerInstance(Locale.CHINA).format(info.records)
    val hasDetails = info.details.optJSONArray("summary")?.length()?.let { it > 0 } == true
    val auto = info.autoPolicy
    val last = info.lastSync
    val problem = message.ifBlank { info.autoError }
    LazyColumn(Modifier.fillMaxSize().navigationBarsPadding(), contentPadding = PageSpace.padding,
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Box {
                SettingsHero(Glyph.Refresh, if (last > 0) "上次同步 · " + syncTime(last) else "同步状态",
                    if (last > 0) "已同步 $count 条记录" else "已连接 ${id.title}",
                    when {
                        info.phase.isNotBlank() -> info.phase
                        problem.isNotBlank() -> "上次操作未完成，请查看下方提示。"
                        info.conflicts.isNotEmpty() -> "${info.pending} 条待匹配 · ${info.conflicts.size} 项冲突"
                        last <= 0 -> "首次同步后会显示记录数和同步时间。"
                        info.pending > 0 -> "${info.pending} 条待匹配 · 已保留未关联的记录"
                        else -> "0 条待匹配 · 本机和云端已同步"
                    }) {
                    SettingsAction(if (enabled) "立即同步" else "正在处理…", icon = Glyph.Refresh, enabled = enabled, click = onSync)
                }
                Box(Modifier.align(Alignment.TopEnd).padding(4.dp)) {
                    GlyphButton(Glyph.Info, "同步结果", { details = true })
                }
            }
        }
        if (problem.isNotBlank()) item { SettingsNote(problem, Glyph.Warning, error = true) }
        if (hasConflicts) item {
            PreferencePanel {
                SettingsRow(Glyph.Warning, "待处理的冲突 · $conflictCount 项", if (manual) "收起列表" else "查看详情",
                    arrow = false, onClick = { manual = !manual })
            }
        }
        if (manual) conflictItems(info, enabled, resolve)
        item {
            PreferenceSection("同步账号") {
                StoragePicker(id, enabled, select)
                PreferenceLine(inset = true)
                SettingsRow(Glyph.Account, "已连接账号", "已连接", info.accountLabel ?: id.title, accent = true)
            }
            Spacer(Modifier.height(10.dp))
            SettingsNote("两台设备需选择相同存储方式，并登录同一账号。同步内容包括每日推荐的实际收听时长和反馈。", null)
        }
        item {
            PreferenceSection("自动同步") {
                if (info.conflictMode != ConflictMode.ASK) {
                    val mode = if (info.conflictMode == ConflictMode.AUTOMATIC) "自动处理" else "手动处理"
                    SettingsRow(null, "遇到冲突时", "恢复询问", "已记住$mode", enabled = enabled,
                        accent = true, arrow = false, onClick = resetChoice)
                    PreferenceLine()
                }
                SettingsToggle("回到应用时同步", auto.foreground, enabled = enabled) { policy(auto.copy(foreground = it)) }
                PreferenceLine()
                SettingsToggle("后台自动同步", auto.periodic, enabled = enabled) { policy(auto.copy(periodic = it)) }
                if (auto.periodic) {
                    Box(Modifier.padding(start = 6.dp, end = 6.dp, bottom = 12.dp)) {
                        SettingsNote("收藏、喜欢、歌单、标记和推荐反馈有变动时立即同步。播放进度和实际收听时长按播放同步间隔发送。间隔越长，流量消耗越少。" +
                            if (id == Storage.SUPABASE) "应用在前台时会检查其他设备的更新时间，有变化才下载。" else "", null)
                    }
                    PreferenceLine()
                    SyncChoice(Glyph.Clock, "播放同步间隔", auto.positionIntervalMinutes, AutoSyncPolicy.playbackMinutes,
                        enabled, { "$it 分钟" }) { minutes -> policy(auto.copy(positionIntervalMinutes = minutes)) }
                    if (id == Storage.SUPABASE) {
                        PreferenceLine()
                        SyncChoice(Glyph.Cloud, "云端检查间隔", auto.peerIntervalSeconds, AutoSyncPolicy.checkSeconds,
                            enabled, { if (it < 60) "$it 秒" else "${it / 60} 分钟" }) { seconds ->
                            policy(auto.copy(peerIntervalSeconds = seconds))
                        }
                    }
                    PreferenceLine()
                    SyncChoice(Glyph.Clock, "空闲同步间隔", auto.intervalMinutes, AutoSyncPolicy.idleMinutes,
                        enabled, { "$it 分钟" }) { minutes -> policy(auto.copy(intervalMinutes = minutes)) }
                }
            }
        }
        if (info.resume != null) item { resume() }
        if (info.metadataPending > 0) item {
            SettingsNote("${info.metadataPending} 部作品的来源信息待补全。${info.metadataError} 下次同步时将重试。", Glyph.Warning, error = true)
        }
        item { SettingsAction("退出此设备", icon = Glyph.SignOut, tone = ActionTone.Neutral, enabled = enabled) { signingOut = true } }
    }
    if (details) androidx.compose.ui.window.Dialog({ details = false }) {
        DialogMotion()
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (hasDetails) SyncResultDetails(info)
            else SettingsNote(if (last == 0L) "完成首次同步后可查看同步明细。" else "上次同步没有分项记录。", panel = true)
            if (auto.periodic) SettingsNote("收藏、喜欢、歌单、标记和推荐反馈有变动时立即同步。播放进度和实际收听时长有变动时约每 ${auto.positionIntervalMinutes} 分钟同步一次。空闲时约每 ${auto.intervalMinutes} 分钟同步一次。", panel = true)
            SettingsAction("关闭", tone = ActionTone.Neutral) { details = false }
        }
    }
    if (signingOut) SettingsConfirm(Glyph.SignOut, "退出此设备？",
        "将断开本机与 ${id.title} 的连接。本机资料和云端记录都会保留。", "退出", { signingOut = false }, enabled) {
        signingOut = false
        logout()
    }
}

@Composable
private fun StoragePicker(id: Storage, enabled: Boolean, select: (Storage) -> Unit) {
    SyncChoice(Glyph.Cloud, "存储方式", id, Storage.entries, enabled, { it.title }, select)
}

@Composable
private fun <T> SyncChoice(icon: Glyph, title: String, current: T, choices: List<T>, enabled: Boolean,
    label: (T) -> String, select: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box {
        SettingsRow(icon, title, label(current), enabled = enabled) { open = true }
        // Anchor the popup to the value, so a full-width row doesn't put it under the leading icon.
        Box(Modifier.align(Alignment.CenterEnd).width(1.dp).height(60.dp)) {
            DropdownMenu(open, { open = false }, modifier = Modifier.width(196.dp).selectableGroup(),
                shape = RoundedCornerShape(18.dp), containerColor = colors.surfaceContainerHigh) {
                choices.forEach { option ->
                    val selected = option == current
                    Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(12.dp))
                        .background(if (selected) colors.primaryContainer else colors.surfaceContainerHigh)
                        .selectable(selected, enabled, Role.RadioButton) {
                            open = false
                            if (!selected) select(option)
                        }.heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                        contentAlignment = Alignment.CenterStart) {
                        Text(label(option), style = MaterialTheme.typography.bodyLarge,
                            color = if (selected) colors.primary else colors.onSurface)
                    }
                }
            }
        }
    }
}

@Composable
private fun SyncSetup(
    info: SyncStatus, enabled: Boolean, message: String, select: (Storage) -> Unit,
    clearError: () -> Unit, connect: (LoginInput) -> Unit, oneDrive: () -> Unit,
) {
    val id = info.provider
    val others = Storage.entries.filterNot { it == id }.map { it.title }
    var waiting by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().navigationBarsPadding().verticalScroll(rememberScrollState())
        .padding(PageSpace.padding), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        PreferencePanel { StoragePicker(id, enabled && !waiting, select) }
        Box(Modifier.padding(bottom = 8.dp)) { SettingsNote("也可以使用 ${others[0]}、${others[1]} 或 ${others[2]}。") }
        if (!info.configured) {
            SettingsNote("此版本暂未启用${id.title}登录。", Glyph.Info, panel = true)
        } else when (id) {
            Storage.WEBDAV -> DavSetup(enabled, message, clearError, connect)
            Storage.GITHUB -> GitHubSetup(enabled, message, clearError, connect, { waiting = it })
            Storage.SUPABASE -> {
                var email by remember { mutableStateOf("") }
                var password by remember { mutableStateOf("") }
                SyncField("邮箱", email, Glyph.Account, enabled, KeyboardType.Email) { email = it; clearError() }
                SyncField("密码", password, Glyph.Key, enabled, KeyboardType.Password) { password = it; clearError() }
                if (message.isNotEmpty()) SettingsNote(message, Glyph.Warning, error = true)
                val valid = enabled && email.isNotBlank() && password.isNotEmpty()
                SettingsAction(if (enabled) "登录并同步" else "正在连接…", icon = Glyph.Refresh, enabled = valid) {
                    connect(LoginInput.Email(email, password))
                }
                SettingsAction("注册账号", icon = Glyph.Account, tone = ActionTone.Neutral, enabled = valid) {
                    connect(LoginInput.Email(email, password, true))
                }
            }
            Storage.ONEDRIVE -> {
                SettingsHero(Glyph.Cloud, "OneDrive", "登录微软账号", "两台设备使用同一账号，授权后开始同步。")
                if (message.isNotEmpty()) SettingsNote(message, Glyph.Warning, error = true)
                SettingsAction(if (enabled) "登录 OneDrive 并同步" else "正在处理…", icon = Glyph.Refresh, enabled = enabled, click = oneDrive)
            }
        }
    }
}

@Composable
private fun SyncField(title: String, value: String, icon: Glyph, enabled: Boolean,
    type: KeyboardType, hint: String? = null, change: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, fontSize = 15.sp)
        OutlinedTextField(value, change, Modifier.fillMaxWidth().heightIn(min = 50.dp).semantics { contentDescription = title },
            enabled = enabled, singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 20.sp),
            shape = RoundedCornerShape(13.dp), leadingIcon = { AppGlyph(icon, Modifier.size(20.dp), c.onSurfaceVariant) },
            keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false,
                imeAction = if (type == KeyboardType.Password) ImeAction.Done else ImeAction.Next),
            visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
            colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = c.surfaceContainerLow,
                focusedContainerColor = c.surfaceContainerLow, unfocusedBorderColor = c.outlineVariant))
        if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, fontSize = 13.sp, lineHeight = 20.sp,
            color = c.onSurfaceVariant)
    }
}

@Composable
private fun DavSetup(enabled: Boolean, message: String, clearError: () -> Unit, connect: (LoginInput) -> Unit) {
    var url by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val jianguo = remember(url) { url.trim().toUri().host.equals("dav.jianguoyun.com", ignoreCase = true) }
    SyncField("HTTPS 文件夹地址", url, Glyph.Globe, enabled, KeyboardType.Uri,
        if (jianguo) "连接后自动创建或复用 ASMRplayer 文件夹。"
        else "自动在此地址下创建或复用 ASMRplayer 文件夹。若地址已指向该文件夹，则直接使用。") { url = it; clearError() }
    SyncField(if (jianguo) "坚果云账号邮箱" else "用户名", user, Glyph.Account, enabled,
        if (jianguo) KeyboardType.Email else KeyboardType.Text,
        if (jianguo) "填写注册邮箱。" else "填写服务商提供的 WebDAV 用户名，可能是账号或邮箱。请勿填写应用名称。") { user = it; clearError() }
    SyncField(if (jianguo) "第三方应用密码" else "密码或应用密码", password, Glyph.Key, enabled, KeyboardType.Password,
        if (jianguo) "在坚果云的「账户信息 → 安全选项 → 第三方应用管理」中生成。请勿使用登录密码。"
        else "填写 WebDAV 密码。若服务商要求应用密码，请在账号安全设置中生成。") { password = it; clearError() }
    if (message.isNotBlank()) SettingsNote(message, Glyph.Warning, error = true)
    SettingsAction(when {
        !enabled -> "正在连接…"
        message.isNotBlank() -> "重新连接并同步"
        else -> "连接 WebDAV 并同步"
    }, icon = Glyph.Refresh, enabled = enabled && url.isNotBlank() && user.isNotBlank() && password.isNotEmpty()) {
        connect(LoginInput.WebDav(url, user, password))
    }
}

@Composable
private fun GitHubSetup(enabled: Boolean, message: String, clearError: () -> Unit,
    connect: (LoginInput) -> Unit, waiting: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var challenge by remember { mutableStateOf<GitHubAuthorization.Challenge?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf("") }
    var useToken by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    val ready = enabled && job == null
    fun authorize(block: suspend () -> Unit) {
        clearError()
        error = ""
        waiting(true)
        job = scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "GitHub 登录未完成" }
            finally { job = null; waiting(false) }
        }
    }
    val code = challenge
    if (useToken) {
        SyncField("GitHub 访问令牌", token, Glyph.Key, ready, KeyboardType.Password,
            "使用有 Gist 读写权限的令牌。") { token = it; clearError() }
    } else {
        SettingsHero(Glyph.Cloud, "GitHub Gist", if (code == null) "连接 GitHub" else "授权码  ${code.userCode}",
            if (code == null) "在浏览器中完成授权，两台设备请使用同一账号。" else "复制授权码后，在 GitHub 中确认登录。")
    }
    SettingsNote("知道秘密 Gist 链接的人可以读取同步内容。", Glyph.ShieldCheck)
    val problem = message.ifBlank { error }
    if (problem.isNotBlank()) SettingsNote(problem, Glyph.Warning, error = true)
    if (useToken) {
        SettingsAction("绑定 GitHub 并同步", icon = Glyph.Refresh, enabled = ready && token.isNotBlank()) {
            connect(LoginInput.Token(token))
        }
    } else if (code == null) {
        SettingsAction(if (ready) "登录 GitHub 并同步" else "正在连接…", icon = Glyph.Refresh, enabled = ready) {
            authorize { challenge = withContext(Dispatchers.IO) { GitHubAuthorization.begin() } }
        }
    } else {
        SettingsAction(if (ready) "复制授权码并打开 GitHub" else "等待 GitHub 授权…", icon = Glyph.Copy, enabled = ready) {
            authorize {
                try {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("GitHub 授权码", code.userCode))
                    androidx.browser.customtabs.CustomTabsIntent.Builder().build()
                        .launchUrl(context, GitHubAuthorization.browserUrl.toUri())
                    connect(LoginInput.GitHubGrant(GitHubAuthorization.awaitGrant(code)))
                } finally { challenge = null }
            }
        }
        SettingsAction("取消登录", tone = ActionTone.Neutral) { job?.cancel(); challenge = null }
    }
    if (code == null) SettingsAction(if (useToken) "使用浏览器登录" else "使用访问令牌", icon = if (useToken) Glyph.Globe else Glyph.Key, tone = ActionTone.Neutral, enabled = ready) {
        useToken = !useToken
        token = ""
        error = ""
        clearError()
    }
}

private fun LazyListScope.conflictItems(info: SyncStatus, enabled: Boolean, resolve: (String, String, Long) -> Unit) {
    for (c in info.conflicts) item(key = c.key) { MaintenanceCard {
        Text(c.label)
        for (r in c.choices) {
            val value = r.optJSONObject("value")
            val summary = when {
                value?.has("items") == true -> "${value.optString("name")} · ${value.optJSONArray("items")?.length() ?: 0} 首"
                value != null -> "${value.optLong("positionMs") / 1000} 秒 ${value.optString("note")} ${if (value.optBoolean("completed")) "已听完" else ""}"
                r.isNull("value") -> "已删除"
                r.optBoolean("value") -> "已收藏"
                else -> "未收藏"
            }
            val device = value?.optString("deviceName")?.takeIf { it.isNotBlank() } ?: "设备 ${r.getString("device").take(8)}"
            SettingsAction("采用 $device · $summary", tone = ActionTone.Neutral, enabled = enabled) {
                resolve(c.key, r.getString("device"), r.getLong("seq"))
            }
        }
    } }
}
