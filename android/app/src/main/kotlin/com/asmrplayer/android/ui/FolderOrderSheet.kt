package com.asmrplayer.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.asmrplayer.android.data.*
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FolderOrderSheet(versions: List<VersionDetail>, prefs: FilePreferences, initial: WorkOrder,
    close: () -> Unit, save: (WorkOrder) -> Unit) {
    var edits by remember(initial) { mutableStateOf(initial) }
    val mode = edits.mode ?: prefs.continuation
    val plan = remember(versions, prefs, edits) { FolderSequence.plan(versions, prefs, edits) }
    val folders = plan.folders
    val selected = folders.count { it.selected(edits) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableIntStateOf(-1) }
    var target by remember { mutableIntStateOf(-1) }
    var dragY by remember { mutableFloatStateOf(0f) }
    fun move(from: Int, to: Int): Boolean {
        if (from !in folders.indices || to !in folders.indices || from == to) return false
        val keys = folders.map { it.key }.toMutableList()
        keys.add(to, keys.removeAt(from))
        edits = edits.copy(order = keys)
        return true
    }

    PlayerSheet("播放顺序", close, contentScrolls = true) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ContinuationMode.entries.forEach { option ->
                    ChoiceChip(mode == option, { edits = edits.copy(mode = option) }, { Text(option.label) })
                }
            }
            if (edits.mode != null) MotionTextButton({ edits = edits.copy(mode = null) }) {
                Text("跟随文件偏好（${prefs.continuation.label}）")
            }
            if (mode == ContinuationMode.Off) {
                Text("只播放当前目录。选择持续播放后可勾选目录、长按拖动排序。", Modifier.padding(vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium)
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (selected > 0) "播放 $selected 个目录 · 跳过 ${folders.size - selected} 个" else "请至少保留一个目录",
                        Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selected == 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    MotionTextButton({ edits = WorkOrder(mode = edits.mode) }) { Text("恢复自动排序") }
                }
                LazyColumn(Modifier.weight(1f, fill = false), state = list) {
                    itemsIndexed(folders, key = { _, folder -> folder.key }) { index, folder ->
                        val enabled = folder.selected(edits)
                        val title = folder.path.ifBlank { "根目录" }
                        val reason = when {
                            !enabled -> folder.reason.ifBlank { "已跳过" }
                            !folder.automatic -> "手动加入"
                            else -> folder.reason
                        }
                        Row(Modifier.fillMaxWidth().background(if (dragging >= 0 && target == index)
                            MaterialTheme.colorScheme.secondaryContainer else Color.Transparent),
                            verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(44.dp).semantics {
                                contentDescription = "长按拖动 $title"
                                customActions = listOfNotNull(
                                    if (index > 0) CustomAccessibilityAction("上移") { move(index, index-1) } else null,
                                    if (index < folders.lastIndex) CustomAccessibilityAction("下移") { move(index, index+1) } else null)
                            }.pointerInput(folders, index) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = {
                                        dragging = index
                                        target = index
                                        dragY = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                                            ?.let { it.offset + it.size / 2f } ?: 0f
                                    },
                                    onDragCancel = { dragging = -1 },
                                    onDragEnd = { move(index, target); dragging = -1 }
                                ) { change, amount ->
                                    change.consume()
                                    dragY += amount.y
                                    val layout = list.layoutInfo
                                    layout.visibleItemsInfo.firstOrNull { dragY >= it.offset && dragY < it.offset + it.size }
                                        ?.let { target = it.index }
                                    if (dragY > layout.viewportEndOffset - 36.dp.toPx()) scope.launch { list.scrollBy(24f) }
                                    else if (dragY < 36.dp.toPx()) scope.launch { list.scrollBy(-24f) }
                                }
                            }, contentAlignment = Alignment.Center) { AppGlyph(Glyph.Drag) }
                            Row(Modifier.weight(1f).toggleable(enabled, role = Role.Checkbox) { edits = edits.select(folder, it) }
                                .heightIn(min = 60.dp).padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Checkbox(enabled, null)
                                Column(Modifier.weight(1f)) {
                                    Text(title, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                    val count = if (enabled && folder.key !in edits.included) folder.automaticTracks.size else folder.tracks.size
                                    Text(if (dragging == index) "松开移至第 ${target+1} 项" else
                                        listOf(folder.format.uppercase(), "$count 轨", reason).filter { it.isNotBlank() }.joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
            Text("只对本作品生效，下次播放时应用。", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.End) {
                MotionTextButton(close) { Text("取消") }
                MotionButton({ save(edits) }, enabled = mode == ContinuationMode.Off || selected > 0) { Text("保存") }
            }
        }
    }
}
