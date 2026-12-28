package com.asmrplayer.android.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.asmrplayer.android.data.*

internal data class DetailFolder(val count: Int, val duration: String?, val extra: Boolean)

internal fun detailFolders(groups: List<Pair<String, String>>, tracks: List<VersionDetail>): Map<Pair<String, String>, DetailFolder> {
    val files = tracks.groupBy { it.groupPath to it.format }
    val paths = relativeDirectoryPaths(groups)
    return groups.mapIndexed { index, key ->
        val rows = files[key].orEmpty()
        val total = if (rows.isNotEmpty() && rows.all { (it.durationMs ?: 0) > 0 })
            progressClock(rows.sumOf { it.durationMs ?: 0L }) else null
        key to DetailFolder(rows.size, total, isSupplementaryDirectory(paths[index]))
    }.toMap()
}

@Composable
internal fun DetailTrackTools(
    groups: List<Pair<String, String>>, selected: Pair<String, String>?,
    folders: Map<Pair<String, String>, DetailFolder>, mode: ContinuationMode, enabled: Boolean, hasTracks: Boolean,
    choose: (Pair<String, String>) -> Unit, order: () -> Unit, pick: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth < 360.dp
        val wrap = with(LocalDensity.current) { maxWidth < 300.sp.toDp() }
        val style = MaterialTheme.typography.bodyMedium.copy(fontSize = if (narrow) 13.sp else 14.sp)
        @Composable fun tool(name: String, glyph: Glyph, action: () -> Unit, available: Boolean, hint: String) {
            val touch = remember { MutableInteractionSource() }
            Row(Modifier.clip(RoundedCornerShape(8.dp)).pressMotion(touch)
                .clickable(touch, ripple(), available, role = Role.Button, onClick = action)
                .heightIn(min = 48.dp).semantics { contentDescription = hint },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (narrow) 4.dp else 6.dp)) {
                val ink = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (available) 1f else .45f)
                AppGlyph(glyph, Modifier.size(18.dp), ink)
                Text(name, style = style, color = ink)
            }
        }
        @Composable fun tools() {
            tool(mode.label, Glyph.ListRestart, order, enabled, "播放顺序 · ${mode.label}")
            tool("选择音轨", Glyph.ListChecks, pick, enabled && hasTracks, "选择音轨")
        }
        if (wrap) {
            Column {
                GroupPicker(groups, selected, Modifier.fillMaxWidth(), folders, choose)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(18.dp)) { tools() }
            }
        } else {
            Row(Modifier.fillMaxWidth().heightIn(min = if (narrow) 48.dp else 56.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (narrow) 12.dp else 18.dp)) {
                GroupPicker(groups, selected, Modifier.weight(1f), folders, choose)
                tools()
            }
        }
    }
}

@Composable
internal fun GroupPicker(
    groups: List<Pair<String, String>>, selected: Pair<String, String>?, modifier: Modifier = Modifier,
    folders: Map<Pair<String, String>, DetailFolder> = emptyMap(), choose: (Pair<String, String>) -> Unit,
) {
    if (groups.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    val current = selected?.takeIf { it in groups } ?: groups.first()
    val name = current.first.ifBlank { "根目录" }
    val label = if (groups.count { it.first == current.first } > 1 || current.first.isBlank())
        listOf(name, current.second.uppercase()).filter { it.isNotEmpty() }.joinToString(" · ") else name
    val source = remember { MutableInteractionSource() }
    val angle by animateFloatAsState(if (expanded) 180f else 0f,
        if (LocalUiMotion.current) tween(200, easing = MotionEase) else snap(), label = "folder arrow")
    Row(modifier.clip(RoundedCornerShape(8.dp)).pressMotion(source)
        .clickable(source, ripple(), role = Role.Button) { expanded = true }.heightIn(min = 48.dp)
        .semantics { contentDescription = "目录 · $label" },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        AppGlyph(Glyph.FolderOpen, Modifier.size(18.dp))
        Text(label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        AppGlyph(Glyph.ChevronDown, Modifier.size(16.dp).rotate(angle))
    }
    if (expanded) DetailSheet("选择音轨目录", { expanded = false }) {
        val sections = remember(groups, folders) {
            groups.groupBy { folders[it]?.extra == true }.toSortedMap().values.toList()
        }
        val start = sections.flatMap { listOf(null) + it }.indexOf(current).coerceAtLeast(1) - 1
        val list = rememberLazyListState(initialFirstVisibleItemIndex = start)
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth(), state = list,
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 12.dp)) {
            sections.forEach { entries ->
                item {
                    val title = if (folders[entries.first()]?.extra == true) "特典" else "正篇"
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        Text("${entries.size} 个目录", style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                itemsIndexed(entries, key = { _, pair -> "${pair.first.length}:${pair.first}:${pair.second}" }) { index, pair ->
                    val selectedRow = current == pair
                    val data = folders[pair]
                    val value = listOfNotNull("当前".takeIf { selectedRow }, data?.let { "${it.count} 轨" }).joinToString(" · ")
                    ChoiceSurface(index, entries.size, selectedRow, entries.getOrNull(index-1) == current,
                        { expanded = false; choose(pair) }) {
                        SheetLabel(if (selectedRow) Glyph.FolderOpen else Glyph.Folder, pair.first.ifBlank { "根目录" },
                            listOfNotNull(pair.second.uppercase(), data?.duration).joinToString("  ·  "), value)
                    }
                }
            }
        }
    }
}

@Composable
private fun ChoiceSurface(index: Int, size: Int, checked: Boolean, previous: Boolean, click: () -> Unit,
    multiple: Boolean = false, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val first = index == 0
    val last = index == size - 1
    val top = if (first) 20.dp else 0.dp
    val end = if (last) 20.dp else 0.dp
    val touch = remember { MutableInteractionSource() }
    val choose = if (multiple) Modifier.toggleable(checked, touch, ripple(), enabled, Role.Checkbox) { click() }
        else Modifier.selectable(checked, touch, ripple(), enabled, Role.RadioButton, click)
    val pad = if (multiple) 6.dp else 4.dp
    Box(Modifier.fillMaxWidth().background(colors.surfaceContainerLow, RoundedCornerShape(top, top, end, end))
        .padding(horizontal = pad).padding(top = if (first) pad else 0.dp, bottom = if (last) pad else 0.dp)) {
        if (!first && !checked && !previous) HorizontalDivider(Modifier.padding(start = 48.dp, end = 12.dp), color = colors.outlineVariant)
        val ink = motionColor(if (checked) colors.primary else colors.onSurface)
        CompositionLocalProvider(LocalContentColor provides ink.copy(alpha = if (enabled) 1f else .5f)) {
            Row(Modifier.fillMaxWidth().padding(vertical = if (multiple) 1.dp else 0.dp)
                .clip(RoundedCornerShape(16.dp)).background(motionColor(if (checked) colors.primaryContainer else Color.Transparent))
                .then(choose).heightIn(min = if (multiple) 60.dp else 68.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
                content = content)
        }
    }
}

@Composable
private fun RowScope.SheetLabel(icon: Glyph, title: String, detail: String, value: String) {
    AppGlyph(icon, Modifier.size(22.dp))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (value.isNotBlank()) Text(value, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun DetailOrderPicker(prefs: FilePreferences, override: ContinuationMode?, close: () -> Unit,
    editFolders: () -> Unit, choose: (ContinuationMode?) -> Unit) {
    val selected = override ?: prefs.continuation
    val colors = MaterialTheme.colorScheme
    DetailSheet("播放顺序", close) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp).padding(top = 12.dp)) {
            val modes = ContinuationMode.entries
            modes.forEachIndexed { index, mode ->
                val (icon, summary) = when (mode) {
                    ContinuationMode.Off -> Glyph.Folder to "播完当前目录就停止"
                    ContinuationMode.Preferred -> Glyph.ListRestart to "按文件偏好选择后续目录"
                    ContinuationMode.All -> Glyph.FolderTree to "依次播放所有目录"
                }
                ChoiceSurface(index, modes.size, selected == mode, modes.getOrNull(index-1) == selected,
                    { if (selected == mode) close() else choose(mode) }) {
                    SheetLabel(icon, mode.label, summary, if (selected == mode) "当前" else "")
                }
            }
            val summary = listOfNotNull(
                prefs.format.takeUnless { it == AudioFormatPreference.Any }?.let { "${it.label} 优先" },
                prefs.effects.takeUnless { it == EffectPreference.Any }?.label,
                if (prefs.includeBonus) "包含特典" else "跳过特典",
            ).joinToString("，")
            Row(Modifier.padding(start = 10.dp, top = 10.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("当前偏好为$summary。", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant)
                MotionTextButton(editFolders) { Text("目录排序") }
            }
            if (override != null) MotionTextButton({ choose(null) }) { Text("跟随播放偏好（${prefs.continuation.label}）") }
        }
    }
}

internal data class DetailChoice(val id: String, val title: String, val durationMs: Long?)
private const val SelectionLimit = 500

@Composable
internal fun DetailTrackPicker(folder: String, choices: List<DetailChoice>, busy: Boolean, close: () -> Unit,
    submit: (List<String>) -> Unit) {
    var query by rememberSaveable(folder) { mutableStateOf("") }
    var search by rememberSaveable(folder) { mutableStateOf(false) }
    var picked by rememberSaveable(folder) { mutableStateOf(emptyList<String>()) }
    val filtered = remember(query, choices) { choices.filter { it.title.contains(query.trim(), true) } }
    val selected = remember(picked, choices) { picked.toSet().intersect(choices.map { it.id }.toSet()) }
    val matches = remember(filtered) { filtered.mapTo(linkedSetOf()) { it.id } }
    val matched = selected.count { it in matches }
    val remaining = SelectionLimit - selected.size
    val clear = matched > 0 && (matched == matches.size || remaining == 0)
    val colors = MaterialTheme.colorScheme
    DetailSheet("选择音轨", close) {
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(folder.ifBlank { "根目录" }, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                Text("  ·  已选 ${selected.size} / ${choices.size}", style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant)
            }
            if (choices.size > 6 || search) GlyphButton(Glyph.Search, "搜索音轨", {
                search = !search
                if (!search) query = ""
            })
            MotionTextButton({
                picked = if (clear) (selected - matches).toList()
                    else (selected + matches).take(SelectionLimit)
            }, enabled = matches.isNotEmpty() && !busy && (clear || remaining > 0)) {
                Text(when {
                    clear -> "取消全选"
                    matches.size - matched > remaining && remaining > 0 -> "再选 $remaining 轨"
                    else -> "全选"
                })
            }
        }
        MotionReveal(search) {
            PageSearch(query, { query = it }, "搜索名称", Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp))
        }
        if (choices.size > SelectionLimit) Text("一次最多选择 $SelectionLimit 轨", Modifier.padding(horizontal = 24.dp),
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).padding(horizontal = 14.dp)) {
            if (filtered.isEmpty()) item { Text("没有符合条件的音轨", Modifier.padding(12.dp)) }
            itemsIndexed(filtered, key = { _, item -> item.id }) { index, item ->
                val checked = item.id in selected
                ChoiceSurface(index, filtered.size, checked, filtered.getOrNull(index - 1)?.id in selected,
                    { picked = if (checked) picked - item.id else picked + item.id },
                    multiple = true, enabled = !busy && (checked || selected.size < SelectionLimit)) {
                    AppGlyph(if (checked) Glyph.CircleCheck else Glyph.Circle, Modifier.size(20.dp),
                        tint = if (checked) colors.primary else colors.onSurfaceVariant)
                    Text(trackDisplayTitle(item.title), Modifier.weight(1f), maxLines = 2,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (checked) FontWeight.Bold else FontWeight.Medium)
                    Text(item.durationMs?.takeIf { it > 0 }?.let(::progressClock) ?: "—",
                        color = if (checked) colors.primary else colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        Button({ submit(choices.map { it.id }.filter(selected::contains)) },
            Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 12.dp, bottom = 6.dp).heightIn(min = 52.dp),
            shape = RoundedCornerShape(16.dp), enabled = !busy && selected.isNotEmpty()) {
            AppGlyph(Glyph.ListPlus, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text("加入音轨歌单 · ${selected.size}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
    }
}
