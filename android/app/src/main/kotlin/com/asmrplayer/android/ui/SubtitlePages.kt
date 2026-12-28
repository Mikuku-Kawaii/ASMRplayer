package com.asmrplayer.android.ui

import android.net.Uri
import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import com.asmrplayer.android.subtitles.FloatingSubtitleSettings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import com.asmrplayer.android.subtitles.packCode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.*

@OptIn(ExperimentalLayoutApi::class)
@UnstableApi
@Composable
internal fun SubtitlePage(state: PlayerScreenState, data: LibraryToolsState, model: PlayerViewModel, settings: () -> Unit) {
    val position by model.positionMs.collectAsStateWithLifecycle()
    val version = data.versionId
    var preferredTimeline by rememberSaveable(version) { mutableStateOf<Boolean?>(null) }
    val translatedTimeline = preferredTimeline ?: (data.subtitles?.original?.cues.isNullOrEmpty() && !data.subtitles?.translation?.cues.isNullOrEmpty())
    var follow by rememberSaveable(version) { mutableStateOf(true) }
    val hidden = hiddenCurrent(state)
    val subtitles = data.subtitles
    val timeline = if (translatedTimeline) subtitles?.translation else subtitles?.original
    val cues = (if (translatedTimeline) subtitles?.translation else subtitles?.original)?.cues.orEmpty()

    val offset = (data.preference?.offsetMs ?: 0) + if (translatedTimeline) data.preference?.translationOffsetMs ?: 0 else 0
    val listState = rememberLazyListState()
    val entrance = Modifier.sectionEntrance(translatedTimeline, if (translatedTimeline) 1 else 0)
    val dragging by listState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragging) { if (dragging) follow = false }
    val activeCues by remember(timeline, offset) { derivedStateOf { timeline?.active(position, offset).orEmpty() } }
    val selected by remember(timeline, offset) { derivedStateOf {
        activeCues.lastOrNull()?.let { timeline?.lastStarted(it.startMs) } ?: timeline?.lastStarted(position, offset) ?: -1
    } }
    val motion = LocalUiMotion.current
    var previous by remember(version, translatedTimeline, cues) { mutableIntStateOf(-1) }
    LaunchedEffect(version, cues, selected, follow, hidden, motion) {
        val adjacent = previous >= 0 && kotlin.math.abs(previous - selected) <= 1
        previous = if (follow && !hidden) selected else -1
        if (follow && selected >= 0 && !hidden) {
            val layout = listState.layoutInfo
            val row = layout.visibleItemsInfo.firstOrNull { it.index == selected }
            val margin = (layout.viewportEndOffset - layout.viewportStartOffset) / 10
            if (row == null || row.offset < layout.viewportStartOffset + margin ||
                row.offset + row.size > layout.viewportEndOffset - margin) listState.followLyric(selected, motion && adjacent)
        }
    }
    Column(Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = 20.dp)) {
        Text(displayTitle(state), style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MotionTextButton(settings) { Text("字幕与台本") }
            MotionTextButton(model::togglePlayback, enabled = state.queue.isNotEmpty()) { Text(if (state.playRequested) "暂停" else "播放") }
        }
        when {
            hidden -> EmptyContent("内容已隐藏", "开启 NSFW 显示后可以查看对应字幕。", Glyph.Eye)
            version == null -> EmptyContent("当前没有可绑定字幕的音轨", "请从音频库播放具体音轨版本。", Glyph.Audio)
            data.subtitleBusy -> LoadingRing()
            data.subtitleError != null -> {
                Text(data.subtitleError, color = MaterialTheme.colorScheme.error)
                MotionTextButton(model.tools::retrySubtitles) { Text("重新加载字幕") }
            }
            else -> {
                PageTabs(translatedTimeline, listOf(false to "原文时间轴", true to "译文时间轴")) { preferredTimeline = it }
                ChoiceChip(follow, { follow = !follow }, { Text(if (follow) "跟随播放" else "回到当前句") })
                val error = if (translatedTimeline) subtitles?.translationError else subtitles?.originalError
                if (error != null) {
                    MaintenanceHint(error, error = true)
                    MotionTextButton({ model.tools.retrySubtitle(translatedTimeline) }, enabled = !data.subtitleBusy) { Text("重试字幕") }
                } else if (cues.isEmpty()) Text("在「字幕与台本」中选择、导入或关联作品中的字幕。", entrance)
                LazyColumn(Modifier.weight(1f).then(entrance), state = listState, contentPadding = PaddingValues(bottom = 24.dp)) {
                    items(cues.size, key = { it }) { index ->
                        val cue = cues[index]
                        val strength = animateFloatAsState(if (cue in activeCues) 1f else 0f,
                            if (motion) tween(180) else snap(), label = "时间轴高亮")
                        val accent = MaterialTheme.colorScheme.primary
                        Row(Modifier.fillMaxWidth().drawBehind {
                            val alpha = strength.value
                            drawRect(accent.copy(alpha = alpha * .09f))
                            val bar = 3.dp.toPx()
                            val x = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Ltr) 0f else size.width - bar
                            drawRect(accent.copy(alpha = alpha), androidx.compose.ui.geometry.Offset(x, 0f),
                                androidx.compose.ui.geometry.Size(bar, size.height))
                        }.clickable(enabled = state.seekable) { model.seekBookmark(version, (cue.startMs + offset).coerceAtLeast(0)) }
                            .padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(time((cue.startMs + offset).coerceAtLeast(0)), Modifier.alignByBaseline().widthIn(min = 44.dp),
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(cue.text, Modifier.weight(1f).alignByBaseline(), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubtitleChoice(selected: String?, data: LibraryToolsState, inlineChoices: Boolean = false, emptyLabel: String = "不显示", choose: (String?) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Column {
        
        if(inlineChoices && data.sources.size <= 6) {
            ChoiceChip(selected==null,{choose(null)},{Text("不显示")},enabled=!data.subtitleSaving)
            data.sources.forEach { source ->
                ChoiceChip(selected==source.id,{choose(source.id)},{Text(source.title)},enabled=source.available&&!data.subtitleSaving)
            }
        } else
        Box {
            MotionOutlinedButton({ menu = true }, enabled = !data.subtitleSaving, modifier = Modifier.fillMaxWidth()) {
                Text(data.sources.firstOrNull { it.id == selected }?.let { it.title + if (it.available) "" else "（不可用）" } ?: if (selected == null) emptyLabel else "已选文件不可用")
            }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text("不显示") }, onClick = { menu = false; choose(null) })
                data.sources.forEach { source ->
                    DropdownMenuItem(text = { Text(source.title + if (source.available) "" else "（不可用）") }, enabled = source.available,
                        onClick = { menu = false; choose(source.id) })
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubtitleSettingsPage(state: PlayerScreenState, data: LibraryToolsState, tools: LibraryTools,
    inlineChoices: Boolean = false, floating: FloatingSubtitleSettings? = null, openPage: (String) -> Unit = {},
    import: (String, Boolean) -> Unit) {
    val version = data.versionId
    val pref = data.preference
    val hidden = hiddenCurrent(state)
    var originalOffset by rememberSaveable(version, pref?.offsetMs) { mutableStateOf(secondsText(pref?.offsetMs ?: 0)) }
    var translationOffset by rememberSaveable(version, pref?.translationOffsetMs) { mutableStateOf(secondsText(pref?.translationOffsetMs ?: 0)) }
    var assetRole by rememberSaveable(version) { mutableStateOf<Boolean?>(null) }
    var packVersion by rememberSaveable { mutableStateOf<String?>(null) }
    val pickPack = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = packVersion
        packVersion = null
        if (uri != null && target != null) tools.importPack(target, uri)
    }
    var expandedRole by rememberSaveable(version) { mutableStateOf<Boolean?>(null) }
    val first = secondsToMillis(originalOffset)?.takeIf { it in -600_000..600_000 }
    val second = secondsToMillis(translationOffset)?.takeIf { it in -600_000..600_000 }
    LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PageSpace.padding, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (!inlineChoices && floating != null) item { GlobalSubtitles(tools, floating, openPage) }
        if (inlineChoices) item { Text("当前音轨", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(displayTitle(state), style = MaterialTheme.typography.titleMedium) }
        if (version != null && !hidden) item {
            val actions = @Composable {
                if (inlineChoices || data.packMessage != null)
                    MaintenanceHint(data.packMessage ?: "按作品编号匹配字幕，优先官中和人工汉化，缺少时再用 AI 字幕。")
                val importZip = {
                    packVersion = version
                    pickPack.launch(arrayOf("application/zip", "application/x-zip-compressed"))
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (inlineChoices) {
                        MotionOutlinedButton({ tools.refreshPacks(version) }) { Text("多来源抓取") }
                        MotionTextButton(importZip, enabled = packVersion == null) { Text("导入 ZIP 字幕包") }
                    } else {
                        val button = Modifier.weight(1f).heightIn(min = 48.dp)
                        val colors = MaterialTheme.colorScheme
                        FilledTonalButton({ tools.refreshPacks(version) }, button, shape = RoundedCornerShape(15.dp),
                            contentPadding = PaddingValues(8.dp), colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.primaryContainer, contentColor = colors.primary)) {
                            AppGlyph(Glyph.Cloud, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("多来源抓取")
                        }
                        FilledTonalButton(importZip, button, enabled = packVersion == null, shape = RoundedCornerShape(15.dp),
                            contentPadding = PaddingValues(8.dp), colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.surfaceContainerHigh, contentColor = colors.onSurface)) {
                            AppGlyph(Glyph.Details, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("导入 ZIP")
                        }
                    }
                    val code = state.currentWork?.let { packCode(it.code) ?: packCode(it.title) }
                    if (code?.startsWith("RJ") == true) Box {
                        val browser = LocalUriHandler.current
                        val toolsContext = androidx.compose.ui.platform.LocalContext.current
                        var open by remember { mutableStateOf(false) }
                        if (inlineChoices) MotionTextButton({ open = true }) { Text("手动查找") }
                        else GlyphButton(Glyph.More, "手动查找", { open = true })
                        DropdownMenu(open, { open = false }) {
                            for ((label, link) in listOf(
                                "YAAS" to "https://alist-public.imoutoheaven.org/${Uri.encode("SP后端1[音声分区]")}/LRCs",
                                "来春屋" to "https://t.me/s/kuruHaruga?q=$code",
                                "熊猫字幕" to "https://www.pdsub.com/subtitle?query=$code",
                            )) DropdownMenuItem(text = { Text(label) }, onClick = {
                                open = false
                                runCatching { browser.openUri(link) }.onFailure {
                                    android.widget.Toast.makeText(toolsContext, "无法打开浏览器", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            })
                        }
                    }
                }
            }
            if (inlineChoices) MaintenanceCard { actions() }
            else PreferenceSection("当前音轨", "选择或导入字幕") {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    AppGlyph(Glyph.Audio, Modifier.size(22.dp), MaterialTheme.colorScheme.primary)
                    val work = state.currentWork
                    Column(Modifier.weight(1f)) {
                        Text(displayTitle(state), style = MaterialTheme.typography.titleSmall,
                            maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        work?.let { Text(it.title, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
                    }
                    work?.versions?.firstOrNull { it.id == version }?.let {
                        Text(it.format.uppercase(), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                    }
                }
                for (translation in listOf(false, true)) {
                    val line = if (translation) data.subtitles?.translation else data.subtitles?.original
                    val error = if (translation) data.subtitles?.translationError else data.subtitles?.originalError
                    val status = when {
                        error != null -> "读取失败"
                        line != null -> "${line.cues.size} 句"
                        data.subtitleBusy -> "读取中"
                        data.sources.isEmpty() -> "选择文件"
                        else -> "未启用"
                    }
                    PreferenceLine(inset = true)
                    PreferenceLink(if (translation) Glyph.Captions else Glyph.Details,
                        if (translation) "译文" else "原文", status, expandedRole == translation) {
                        expandedRole = if (expandedRole == translation) null else translation
                    }
                }
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) { actions() }
            }
        }
        if (version == null || hidden) item {
            val hint = if (hidden) "当前内容已隐藏，无法管理这条音轨的字幕。" else "选择音轨后，可在这里管理原文、译文和时间对齐。"
            if (inlineChoices) Text(hint)
            else PreferenceSection("当前音轨") { Box(Modifier.padding(16.dp)) { MaintenanceHint(hint) } }
        }
        else {
            if (data.subtitleSaving || data.subtitleBusy) item { LoadingRing() }
            data.subtitleError?.let { error -> item {
                Text(error, color = MaterialTheme.colorScheme.error)
                MotionTextButton(tools::retrySubtitles) { Text("重新加载字幕") }
            } }
            val roles = if (inlineChoices) listOf(false, true) else listOfNotNull(expandedRole)
            for (translation in roles) sectionItem(key = if (translation) "translation" else "original") {
                val role = if (translation) "译文" else "原文"
                val selected = if (translation) pref?.translationId else pref?.originalId
                val timeline = if (translation) data.subtitles?.translation else data.subtitles?.original
                val error = if (translation) data.subtitles?.translationError else data.subtitles?.originalError
                MaintenanceCard {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("${role}字幕", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        MaintenanceHint(when {
                            error != null -> "读取失败"
                            timeline != null -> "${timeline.cues.size} 句"
                            data.subtitleBusy && (!translation || selected != null) -> "读取中"
                            data.sources.isEmpty() -> "未找到字幕"
                            else -> "未启用"
                        }, error = error != null)
                    }
                    if (data.sources.isNotEmpty() || selected != null)
                        SubtitleChoice(selected, data, inlineChoices, if (error != null) "重新选择字幕" else "不显示") { tools.chooseSubtitle(version, translation, it) }
                    if (error != null) {
                        MaintenanceHint(error, error = true)
                        MotionTextButton({ tools.retrySubtitle(translation) }, enabled = !data.subtitleBusy) { Text("重试${role}") }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MotionOutlinedButton({ import(version, translation) }, enabled = !data.subtitleSaving) { Text("导入${role}文件") }
                        if (data.assets.any { it.available })
                            MotionTextButton({ assetRole = translation }, enabled = !data.subtitleSaving) { Text("从作品附件选择") }
                    }
                }
            }
            if (inlineChoices && assetRole != null) sectionItem(key = "subtitle-assets:$assetRole") {
                Text(if(assetRole==true)"选择作品译文" else "选择作品原文",style=MaterialTheme.typography.titleSmall)
                data.assets.filter{it.available}.forEach { asset ->
                    MotionTextButton({tools.attachSubtitle(version,assetRole==true,asset.uri.toUri(),asset);assetRole=null}){Text(asset.relativePath)}
                }
                MotionTextButton({assetRole=null}){Text("收起附件")}
            }
            if (inlineChoices) sectionItem(key = "subtitle-offset") { MaintenanceCard { DetailDisclosure("时间对齐","整体 ${secondsText(pref?.offsetMs?:0)} 秒 · 译文 ${secondsText(pref?.translationOffsetMs?:0)} 秒") {
                OutlinedTextField(originalOffset, { originalOffset = it }, label = { Text("整体偏移（秒）") }, singleLine = true, isError = first == null,
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "整体偏移（秒）" })
                OutlinedTextField(translationOffset, { translationOffset = it }, label = { Text("译文额外偏移（秒）") }, singleLine = true, isError = second == null,
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "译文额外偏移（秒）" })
                Text("正值延后、负值提前；范围为 ±600 秒。译文会叠加整体偏移。", style = MaterialTheme.typography.bodySmall)
                MotionButton({ if (first != null && second != null) tools.saveOffsets(version, first, second) }, enabled = first != null && second != null && !data.subtitleSaving) { Text("保存偏移") }
            } } }
            else sectionItem(key = "subtitle-offset") {
                PreferenceSection("时间对齐", "仅此音轨") {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        OffsetControl("整体偏移", originalOffset, first) { originalOffset = it }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        OffsetControl("译文额外偏移", translationOffset, second) { translationOffset = it }
                        MaintenanceHint("正值延后，负值提前。译文会叠加整体偏移。点击秒数可直接输入。")
                        Spacer(Modifier.height(12.dp))
                        MotionButton({ if (first != null && second != null) tools.saveOffsets(version, first, second) },
                            Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = first != null && second != null && !data.subtitleSaving) { Text("保存偏移") }
                    }
                }
            }
        }
    }
    if(!inlineChoices)assetRole?.let { translation ->
        PlayerAlertDialog(onDismissRequest = { assetRole = null }, title = { Text(if (translation) "选择作品译文" else "选择作品原文") }, text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(data.assets.filter { it.available }, key = { it.id }) { asset ->
                    MotionTextButton({ if (version != null) tools.attachSubtitle(version, translation, asset.uri.toUri(), asset); assetRole = null }) { Text(asset.relativePath) }
                }
            }
        }, confirmButton = { MotionTextButton({ assetRole = null }) { Text("关闭") } })
    }
}

@Composable
private fun GlobalSubtitles(tools: LibraryTools, settings: FloatingSubtitleSettings, open: (String) -> Unit) {
    val auto by tools.onlinePacks.collectAsStateWithLifecycle()
    val enabled by settings.enabled.collectAsStateWithLifecycle()
    val options by settings.options.collectAsStateWithLifecycle()
    var changeSize by rememberSaveable { mutableStateOf(false) }
    var size by remember { mutableIntStateOf(settings.scriptSize.toInt()) }
    PreferenceSection("所有作品", "自动保存") {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            AppGlyph(Glyph.Captions, Modifier.size(22.dp), MaterialTheme.colorScheme.onSurfaceVariant)
            ToggleRow("自动抓取字幕", "缺失时优先查找官中和人工汉化，再用 AI 字幕补齐。", auto, true, tools::enableOnlinePacks)
        }
        PreferenceLine(inset = true)
        PreferenceLink(Glyph.Type, "台本字号", "$size sp") { changeSize = true }
        PreferenceLine(inset = true)
        PreferenceLink(Glyph.FloatingCaptions, "悬浮字幕",
            if (!enabled) "已关闭" else if (options.always) "一直显示" else "仅后台显示", enabled) {
            open("floating-subtitles")
        }
    }
    if (changeSize) PlayerAlertDialog(onDismissRequest = { changeSize = false },
        title = { Text("台本字号") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("听，窗外的雨变小了。", Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    fontSize = size.sp, lineHeight = (size * 1.4f).sp)
                SubtitleSizeControl("台本字号", size, 18, 2) {
                    size = it
                    settings.scriptSize = it.toFloat()
                }
                MaintenanceHint("仅调整播放页的台本，不影响悬浮字幕。")
            }
        }, confirmButton = { MotionTextButton({ changeSize = false }) { Text("完成") } })
}

@Composable
private fun OffsetControl(label: String, text: String, millis: Long?, change: (String) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val stepper = @Composable {
        Row(Modifier.clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
            verticalAlignment = Alignment.CenterVertically) {
            GlyphButton(Glyph.Minus, "减少$label", {
                change(secondsText(((millis ?: 0L) - 100L).coerceAtLeast(-600000L)))
            }, millis != null && millis > -600000)
            val value = millis?.let {
                val raw = secondsText(it).trimEnd('0').let { n -> if (n.endsWith('.')) n + "0" else n }
                (if (it > 0) "+" else "") + raw + " 秒"
            } ?: "无效"
            Box(Modifier.clickable { editing = true }.sizeIn(minWidth = 64.dp, minHeight = 48.dp),
                contentAlignment = Alignment.Center) {
                Text(value, color = if (millis == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium)
            }
            GlyphButton(Glyph.Plus, "增加$label", {
                change(secondsText(((millis ?: 0L) + 100L).coerceAtMost(600000L)))
            }, millis != null && millis < 600000)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        if (maxWidth < 292.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.15f)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { Text(label); stepper() }
        else Row(verticalAlignment = Alignment.CenterVertically) { Text(label, Modifier.weight(1f)); stepper() }
    }
    if (editing) {
        var draft by rememberSaveable { mutableStateOf(text) }
        val valid = secondsToMillis(draft)?.let { it in -600000L..600000L } == true
        PlayerAlertDialog(onDismissRequest = { editing = false }, title = { Text(label) },
            text = { OutlinedTextField(draft, { draft = it }, label = { Text("偏移秒数（±600）") }, singleLine = true, isError = !valid) },
            confirmButton = { MotionTextButton({ change(draft); editing = false }, enabled = valid) { Text("确定") } },
            dismissButton = { MotionTextButton({ editing = false }) { Text("取消") } })
    }
}
