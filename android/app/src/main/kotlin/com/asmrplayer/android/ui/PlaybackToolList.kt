package com.asmrplayer.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun PlaybackToolList(
    speed: Float, looping: Boolean, markerTime: String, marked: Boolean, canMark: Boolean,
    addMarker: () -> Unit, showTool: (String) -> Unit, downloads: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        ToolRow(Glyph.Captions, "字幕与字号", actionLabel = "选择字幕来源、字号与时间对齐") { showTool("subtitle") }
        ToolRow(Glyph.Speed, "播放速度", value = "$speed×") { showTool("speed") }
        ToolRow(Glyph.Repeat, "A–B 循环", value = if (looping) "已开启" else "未开启") { showTool("ab") }
        HorizontalDivider(Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            color = MaterialTheme.colorScheme.outlineVariant)
        Row(verticalAlignment = Alignment.CenterVertically) {
            ToolRow(if (marked) Glyph.Check else Glyph.AddMarker, if (marked) "已添加标记" else "添加标记",
                value = markerTime.takeUnless { marked }, modifier = Modifier.weight(1f),
                enabled = canMark, opensPage = false, action = addMarker)
            if (marked) MotionTextButton({ showTool("edit-note") }) { Text("备注") }
        }
        ToolRow(Glyph.Marker, "当前音轨标记", actionLabel = "查看、定位或编辑标记") { showTool("bookmarks") }
        ToolRow(Glyph.Download, "下载管理", action = downloads)
    }
}

@Composable
private fun ToolRow(
    icon: Glyph, title: String, modifier: Modifier = Modifier, value: String? = null,
    enabled: Boolean = true, opensPage: Boolean = true,
    actionLabel: String? = null, action: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val ink = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = .38f)
    val source = remember { MutableInteractionSource() }
    Row(modifier.fillMaxWidth().heightIn(min = 52.dp).pressMotion(source, .985f)
        .clip(RoundedCornerShape(12.dp))
        .clickable(interactionSource = source, enabled = enabled, role = Role.Button, onClickLabel = actionLabel, onClick = action)
        .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AppGlyph(icon, Modifier.size(20.dp), ink)
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = ink)
        if (value != null) Text(value, style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) colors.onSurfaceVariant else ink)
        if (opensPage) AppGlyph(Glyph.ChevronRight, Modifier.size(18.dp), colors.onSurfaceVariant)
    }
}
