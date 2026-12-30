package com.asmrplayer.android.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.online.ProviderAccount
import com.asmrplayer.android.BuildConfig
import com.asmrplayer.core.TonePreset
import com.asmrplayer.android.LibraryToolsState
import com.asmrplayer.android.MaintenanceState
import com.asmrplayer.android.OnlineScreenState
import com.asmrplayer.android.PlayerScreenState
import com.asmrplayer.android.PlayerViewModel
import com.asmrplayer.android.data.EffectPreference
import com.asmrplayer.android.data.AudioFormatPreference
import com.asmrplayer.android.data.ContinuationMode

private data class SettingEntry(
    val group: String, val title: String, val icon: Glyph, val route: String, val keywords: String,
) {
    fun matches(query: String) = listOf(title, group, keywords).any { it.contains(query, ignoreCase = true) }
}

private val settingsEntries = listOf(
    SettingEntry("常用设置", "播放偏好", Glyph.Audio, "file-preferences",
        "文件偏好 有效果音 无效果音 有音效 无音效 SE MP3 WAV 音频格式 连播 播放顺序 特典 跨文件夹持续播放"),
    SettingEntry("常用设置", "外观", Glyph.Palette, "appearance",
        "颜色预设 主题 配色 浅色 深色 明暗模式 跟随系统 低效果模式 关闭动效 " + ColorPreset.entries.joinToString(" ") { it.label }),
    SettingEntry("收听与音效", "每日推荐", Glyph.Star, "daily-settings", "作品集 标签 偏好 不喜欢 离线 每日数量 探索新内容"),
    SettingEntry("收听与音效", "字幕与台本", Glyph.Captions, "subtitle-settings",
        "字幕设置 原文 译文 导入 字号 时间偏移 时间对齐 多来源抓取 ZIP 自动抓取字幕 来春屋 YAAS LRCLIB"),
    SettingEntry("收听与音效", "悬浮字幕", Glyph.FloatingCaptions, "floating-subtitles",
        "悬浮窗权限 仅后台显示 一直显示 显示底色 背景 字号 暂停时保留"),
    SettingEntry("收听与音效", "音效与均衡器", Glyph.Sliders, "effects", "预设 PEQ AutoEQ EQ 左右声道 响度均衡 原声对比"),
    SettingEntry("收听与音效", "耳机与设备", Glyph.Headphones, "headphones", "耳机音效偏好 保存方案 输出设备 自动切换 蓝牙 有线耳机"),
    SettingEntry("显示与隐私", "内容显示", Glyph.Eye, "content-settings", "NSFW 未分级作品 R18 SFW 成人向 全年龄"),
    SettingEntry("显示与隐私", "系统媒体与灵动岛", Glyph.Smartphone, "system-media", "通知 锁屏 媒体隐私 隐藏封面 隐藏标题"),
    SettingEntry("音频库与下载", "作品目录与扫描", Glyph.Folder, "directories", "导入 目录授权 重新扫描 文件夹 本地路径"),
    SettingEntry("音频库与下载", "在线来源", Glyph.Globe, "online-source",
        "asmr.one 账号 收藏 播放列表 镜像 访问凭据 asmrone 个人推荐 同步歌单 API Token"),
    SettingEntry("音频库与下载", "任务中心", Glyph.ListChecks, "tasks", "离线下载 扫描 同步 双端继续收听 下载管理 失败任务"),
    SettingEntry("音频库与下载", "存储与缓存", Glyph.HardDrive, "storage", "下载存储 占用统计 封面缓存 清理缓存 空间不足 清除应用数据 重置 删除本机同步文件 设备 ID"),
    SettingEntry("数据与维护", "跨设备同步", Glyph.Refresh, "sync", "GitHub Gist OneDrive WebDAV Supabase 局域网 自动同步"),
    SettingEntry("数据与维护", "备份与恢复", Glyph.ArchiveRestore, "backup", "资料备份 作品 喜欢 进度 标记 媒体授权 还原 数据迁移"),
    SettingEntry("数据与维护", "应用更新", Glyph.CircleArrowUp, "updates", "检查版本 下载 安装 版本号 更新日志"),
)

internal val settingsTitles = settingsEntries.associate { it.route to it.title } + mapOf(
    "settings" to "设置", "settings-search" to "搜索设置", "online-source/account" to "在线来源",
    "updates/install" to "应用更新", "downloads" to "任务中心",
)

private fun modeName(key: String) = when (key) {
    "light" -> "浅色"
    "dark" -> "深色"
    else -> "跟随系统"
}

@UnstableApi
@Composable
internal fun SettingsPage(state: PlayerScreenState, model: PlayerViewModel, tools: LibraryToolsState,
    online: OnlineScreenState, maintenance: MaintenanceState, search: Boolean, open: (String) -> Unit) {
    if (search) {
        SettingsSearch(open)
        return
    }
    val auto by model.tools.onlinePacks.collectAsStateWithLifecycle()
    val sync by model.syncStatus.collectAsStateWithLifecycle()
    val groups = remember {
        settingsEntries.filter { it.group != "常用设置" && it.route != "floating-subtitles" }.groupBy { it.group }
    }
    fun status(route: String) = when (route) {
        "file-preferences" -> state.filePreferences.summary
        "appearance" -> ColorPreset.from(state.colorPreset).label + " · " + modeName(state.theme)
        "subtitle-settings" -> if (auto) "自动抓取" else "手动选择"
        "content-settings" -> if (state.showNsfw) "显示 NSFW" else "隐藏 NSFW"
        "effects" -> if (state.dsp.bypass) "原声对比" else TonePreset.entries.firstOrNull { it.matches(state.dsp) }?.title ?: "自定义"
        "headphones" -> if (state.headphones.automatic) "自动切换" else
            state.headphones.profiles.firstOrNull { it.id == state.headphones.activeId }?.name ?: "通用音效"
        "system-media" -> if (state.privateMetadata) "隐藏标题与封面" else "显示作品信息"
        "directories" -> if (tools.rootsReady) "${tools.roots.size} 个目录" else "管理授权"
        "online-source" -> if (online.account.apiBase in ProviderAccount.OFFICIAL_BASES)
            "ASMR.one" else "自定义站点"
        "tasks" -> {
            val active = online.tasks.count { it.state in runningStates } +
                tools.scans.values.count { it.running } + if (sync?.phase.isNullOrBlank()) 0 else 1
            if (active > 0) "$active 项进行中" else "下载与扫描"
        }
        "storage" -> maintenance.storage?.let { storageBytes(it.downloadBytes + it.cacheBytes) } ?: "管理空间"
        "sync" -> sync?.let { when {
            it.conflicts.isNotEmpty() -> "${it.conflicts.size} 项冲突"
            it.pending > 0 && it.connected -> "${it.pending} 项待匹配"
            it.connected -> if (it.lastSync > 0) syncTime(it.lastSync) + "同步" else it.provider.title
            else -> "未连接"
        } } ?: "同步设置"
        "backup" -> if (maintenance.relinksReady && maintenance.relinks.isNotEmpty())
            "${maintenance.relinks.size} 项待授权" else "资料与授权"
        "updates" -> BuildConfig.VERSION_NAME
        else -> ""
    }
    LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PageSpace.padding,
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            BoxWithConstraints {
                val cards = @Composable { modifier: Modifier ->
                    settingsEntries.take(2).forEach { entry ->
                        QuickSetting(entry, status(entry.route), modifier) { open(entry.route) }
                    }
                }
                if (maxWidth < 302.dp || LocalDensity.current.fontScale > 1.3f)
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { cards(Modifier.fillMaxWidth()) }
                else Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    cards(Modifier.weight(1f).fillMaxHeight())
                }
            }
        }
        groups.forEach { (group, entries) ->
            item(key = group) {
                PreferenceSection(group) {
                    entries.forEachIndexed { index, entry ->
                        if (index > 0) PreferenceLine(inset = true)
                        PreferenceLink(entry.icon, entry.title, status(entry.route)) { open(entry.route) }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
}

@Composable
private fun QuickSetting(entry: SettingEntry, subtitle: String, modifier: Modifier, open: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val appearance = entry.route == "appearance"
    val accent = if (appearance) c.tertiary else c.primary
    Surface(open, modifier, shape = SettingsShape, color = lerp(c.surfaceContainerLow, accent, .13f)) {
        Box {
            if (appearance) Canvas(Modifier.matchParentSize()) {
                listOf(76, 58, 40).forEach { r ->
                    drawCircle(accent.copy(alpha = .22f), r.dp.toPx(), Offset(size.width, size.height * .87f))
                }
            }
            Column(Modifier.fillMaxWidth().heightIn(min = 108.dp).padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    AppGlyph(entry.icon, Modifier.size(22.dp), accent)
                    Spacer(Modifier.weight(1f))
                    if (!appearance) PreviewWave(Modifier.width(60.dp).height(20.dp), 0f, accent)
                    AppGlyph(Glyph.ChevronRight, Modifier.size(16.dp), c.onSurfaceVariant)
                }
                Spacer(Modifier.height(10.dp))
                Text(entry.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@UnstableApi
@Composable
internal fun FilePreferencesPage(state: PlayerScreenState, model: PlayerViewModel) {
    val p = state.filePreferences
    LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PageSpace.padding,
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { SettingsHero(Glyph.Audio, "默认播放版本", p.summary, "优先播放正片。多个目录匹配时，继续上次收听的目录。") }
        item {
            PreferenceSection("版本选择", "自动保存") {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("效果音版本")
                    PreferenceSegments(EffectPreference.entries, p.effects, { it.label }) {
                        model.setFilePreferences(p.copy(effects = it))
                    }
                    MaintenanceHint("按目录名识别 SE あり、SE なし 等版本。")
                }
                PreferenceLine()
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("音频格式")
                    PreferenceSegments(AudioFormatPreference.entries, p.format, { it.label }) {
                        model.setFilePreferences(p.copy(format = it))
                    }
                }
            }
        }
        item {
            PreferenceSection("跨文件夹持续播放") {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PreferenceSegments(ContinuationMode.entries, p.continuation, { it.label }) {
                        model.setFilePreferences(p.copy(continuation = it))
                    }
                    MaintenanceHint(when (p.continuation) {
                        ContinuationMode.Off -> "播完当前目录后停止。"
                        ContinuationMode.Preferred -> "接着播放后续章节，跳过重复版本、花絮和试听。"
                        ContinuationMode.All -> "依次播放作品的所有目录，包括不同版本。"
                    })
                    ToggleRow("包含特典", "仅在按偏好持续时生效。", p.includeBonus, p.continuation == ContinuationMode.Preferred) {
                        model.setFilePreferences(p.copy(includeBonus = it))
                    }
                }
            }
        }
        item { SettingsNote("偏好不会更改当前播放和下载。单部作品可在详情页的「播放顺序」里单独调整。") }
    }
}

@UnstableApi
@Composable
internal fun AppearancePage(state: PlayerScreenState, model: PlayerViewModel) {
    val c = MaterialTheme.colorScheme
    val dark = c.background.luminance() < .5f
    val current = ColorPreset.from(state.colorPreset)
    LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PageSpace.padding,
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            val playable = state.index in state.queue.indices && !hiddenCurrent(state)
            val position by model.positionMs.collectAsStateWithLifecycle()
            val description = if (playable) (if (state.playing) "正在播放" else "已暂停") +
                "   " + time(position) + " / " + time(state.duration.coerceAtLeast(0)) else "预览标题、说明和播放进度的颜色"
            Box {
                SettingsHero(Glyph.Audio, current.label + if (dark) " · 深色" else " · 浅色",
                    if (playable) displayTitle(state) else "主题预览", description,
                    titleInset = if (playable) 56.dp else 0.dp) {
                    val progress = if (state.duration > 0 && playable) (position.toFloat() / state.duration).coerceIn(0f, 1f) else .38f
                    PreviewWave(Modifier.fillMaxWidth().height(22.dp), progress, c.primary)
                }
                if (playable) FilledIconButton(model::togglePlayback, Modifier.align(Alignment.CenterEnd).padding(end = 16.dp)
                    .size(48.dp).semantics { contentDescription = if (state.playing) "暂停" else "播放" },
                    enabled = state.connected) { AppGlyph(if (state.playing) Glyph.Pause else Glyph.Play, Modifier.size(20.dp)) }
            }
        }
        item {
            Text("颜色预设", Modifier.padding(start = 10.dp, bottom = 8.dp), color = c.primary, style = MaterialTheme.typography.labelLarge)
            BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
                val count = if (maxWidth >= 300.dp && LocalDensity.current.fontScale <= 1.3f) 2 else 1
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ColorPreset.entries.chunked(count).forEach { presets ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            presets.forEach { preset ->
                                PresetOption(preset, dark, current == preset, Modifier.weight(1f)) { model.setColorPreset(preset.key) }
                            }
                        }
                    }
                }
            }
        }
        item {
            PreferenceSection("明暗模式") {
                Box(Modifier.padding(16.dp)) {
                    PreferenceSegments(listOf("system", "light", "dark"), state.theme, ::modeName, choose = model::setTheme)
                }
            }
        }
        item { SettingsNote("播放页沿用当前封面的深色氛围。", null) }
        item { PreferencePanel { SettingsToggle("低效果模式", state.lowEffects, "使用实色表面，减少动画和模糊效果。",
            Glyph.Layers, change = model::setLowEffects) } }
    }
}

@Composable
private fun PresetOption(preset: ColorPreset, dark: Boolean, active: Boolean, modifier: Modifier, choose: () -> Unit) {
    val p = preset.palette(dark)
    val shape = RoundedCornerShape(16.dp)
    val fill = if (active) lerp(p.panel, p.accent, .08f) else p.panel
    Column(modifier.clip(shape).background(fill)
        .border(if (active) 2.dp else 1.dp, if (active) p.accent else p.divider, shape)
        .selectable(active, role = Role.RadioButton, onClick = choose).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(preset.label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = p.ink)
            Canvas(Modifier.size(18.dp)) {
                drawCircle(if (active) p.accent else p.outline, 8.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                if (active) drawCircle(p.accent, 5.dp.toPx())
            }
        }
        Row(Modifier.height(32.dp).clip(RoundedCornerShape(8.dp))) {
            p.swatches.forEachIndexed { i, color ->
                Spacer(Modifier.weight(if (i == 2) 2f else 1f).fillMaxHeight().background(color))
            }
        }
    }
}

@UnstableApi
@Composable
internal fun ContentPreferencesPage(state: PlayerScreenState, model: PlayerViewModel, open: (String) -> Unit) {
    LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PageSpace.padding,
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { SettingsHero(if (state.showNsfw) Glyph.Eye else Glyph.EyeOff, "浏览范围",
            if (state.showNsfw) "已显示敏感内容" else "已隐藏敏感内容",
            if (state.includeUnrated) "未分级作品会显示在列表中。" else "已隐藏未分级作品。") }
        item { PreferenceSection("浏览筛选", "立即生效") {
            SettingsToggle("显示未分级作品", state.includeUnrated, "未分级表示作品尚未标注年龄限制，不代表适合全年龄。", Glyph.Book,
                change = model::setIncludeUnrated)
            PreferenceLine(inset = true)
            SettingsToggle("显示 NSFW 内容", state.showNsfw, "允许在浏览列表中显示标注为 NSFW 的作品。", Glyph.Eye,
                change = model::setShowNsfw)
        } }
        item { SettingsNote("切换筛选后，当前播放和队列会保留。", Glyph.Queue) }
        item { PreferenceSection("相关设置") {
            SettingsRow(Glyph.Lock, "通知与锁屏隐私", if (state.privateMetadata) "已隐藏" else "已显示",
                "管理系统媒体中的标题与封面。") { open("system-media") }
        } }
    }
}

private val settingHints = mapOf(
    "file-preferences" to "效果音版本、格式与跨文件夹播放",
    "appearance" to "主题配色、明暗模式和低效果模式",
    "subtitle-settings" to "自动抓取、原文、译文与时间对齐",
    "floating-subtitles" to "一直显示、仅后台显示、底色与字号",
    "effects" to "声音预设、响度、声道与参数均衡器",
    "headphones" to "保存方案和按设备自动切换",
    "content-settings" to "筛选未分级和 NSFW 作品",
    "system-media" to "通知、锁屏封面和桌面小组件",
    "directories" to "导入作品时预览已关联的字幕",
    "online-source" to "站点、镜像、账号与访问凭据",
    "tasks" to "下载、扫描和同步进度",
    "storage" to "查看下载的字幕文件占用空间",
    "sync" to "连接账号、自动同步与空闲同步间隔",
    "backup" to "导出资料包、恢复前核对与重新授权",
    "updates" to "检查版本、下载更新与安装",
)

@Composable
private fun SettingsSearch(open: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val results = remember(query) {
        val terms = query.trim().split(Regex("\\s+")).filter(String::isNotBlank)
        settingsEntries.filter { entry -> terms.all { term ->
            entry.matches(term) || settingHints.getValue(entry.route).contains(term, ignoreCase = true)
        } }
    }
    val c = MaterialTheme.colorScheme
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    Column(Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = PageSpace.edge),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        TextField(query, { query = it }, Modifier.fillMaxWidth().padding(top = 8.dp).focusRequester(focus),
            placeholder = { Text("搜索名称或关键词") }, singleLine = true,
            leadingIcon = { AppGlyph(Glyph.Search, Modifier.size(20.dp)) },
            trailingIcon = if (query.isEmpty()) null else ({ GlyphButton(Glyph.Close, "清空搜索", { query = "" }) }),
            shape = RoundedCornerShape(28.dp), colors = TextFieldDefaults.colors(
                focusedContainerColor = c.surfaceContainerHigh, unfocusedContainerColor = c.surfaceContainerHigh,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(20.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
            if (query.isNotBlank()) {
                if (results.isEmpty()) item { EmptyContent("没有匹配的设置", "试试“字幕”“下载”或“颜色”等关键词。", Glyph.Search) }
                else item {
                    PreferenceSection("搜索结果", "${results.size} 项") {
                        results.forEachIndexed { i, entry ->
                            if (i > 0) PreferenceLine(inset = true)
                            SettingsRow(entry.icon, entry.title, detail = settingHints.getValue(entry.route)) { open(entry.route) }
                        }
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("常用搜索", style = MaterialTheme.typography.titleLarge)
                    SettingsActions { mod ->
                        SettingsAction("播放偏好", mod, Glyph.Audio, ActionTone.Neutral) { open("file-preferences") }
                        SettingsAction("同步", mod, Glyph.Refresh, ActionTone.Neutral) { open("sync") }
                    }
                    SettingsActions { mod ->
                        SettingsAction("外观", mod, Glyph.Palette, ActionTone.Neutral) { open("appearance") }
                        SettingsAction("耳机", mod, Glyph.Headphones, ActionTone.Neutral) { open("headphones") }
                    }
                }
            }
            item { SettingsNote("支持多个关键词，例如「字幕 偏移」或「通知 封面」。", Glyph.Search) }
        }
    }
}
