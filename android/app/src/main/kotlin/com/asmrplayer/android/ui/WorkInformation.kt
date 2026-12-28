package com.asmrplayer.android.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkInformation(
    code: String?, circle: String, authors: String, dlsite: Boolean, voices: List<String>, tags: List<String>,
    release: String, description: String, duration: String?, voice: (String) -> Unit, tag: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth().padding(20.dp)) {
        Text("作品介绍", style = type.titleMedium, fontWeight = FontWeight.Bold)
        SelectionContainer {
            Text(description.ifBlank { "暂无作品简介" }, Modifier.padding(top = 10.dp), style = type.bodyLarge,
                color = if (description.isBlank()) colors.onSurfaceVariant else colors.onSurface)
        }
        if (tags.isNotEmpty()) FlowRow(Modifier.padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            tags.forEach { label ->
                Surface(onClick = { tag(label) }, shape = RoundedCornerShape(8.dp), color = colors.primaryContainer,
                    contentColor = colors.primary) {
                    Text(label, Modifier.padding(horizontal = 10.dp, vertical = 5.dp), style = type.labelLarge)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Column(Modifier.fillMaxWidth().background(colors.surfaceContainerLow, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp)) {
            if (circle.isNotBlank()) InfoLine(Glyph.Users, "社团") { Text(circle, style = type.bodyMedium) }
            if (voices.isNotEmpty()) InfoLine(Glyph.Mic, "声优") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    voices.forEach { name ->
                        Text(name, Modifier.clickable(onClickLabel = "搜索声优") { voice(name) }
                            .heightIn(min = 48.dp).wrapContentHeight(), color = colors.primary, style = type.bodyMedium)
                    }
                }
            }
            if (duration != null) InfoLine(Glyph.Clock, "目录时长") { Text(duration, style = type.bodyMedium) }
            if (authors.isNotBlank()) InfoLine(Glyph.Edit, "作者") { Text(authors, style = type.bodyMedium) }
            if (release.isNotBlank()) InfoLine(Glyph.Release, "发行") { Text(release, style = type.bodyMedium) }
            if (dlsite) InfoLine(Glyph.Globe, "资料来源") { Text("DLsite", style = type.bodyMedium) }
            if (!code.isNullOrBlank()) DetailCodeRow(code)
        }
    }
}

@Composable
private fun InfoLine(glyph: Glyph, label: String, value: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppGlyph(glyph, Modifier.size(20.dp), colors.onSurfaceVariant)
            Text(label, Modifier.width(64.dp), style = MaterialTheme.typography.titleSmall)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) { value() }
            }
        }
        HorizontalDivider(Modifier.padding(start = 28.dp), color = colors.outlineVariant)
    }
}

@Composable
private fun DetailCodeRow(code: String) {
    val context = LocalContext.current
    var copied by remember(code) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1200); copied = false } }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
        .clickable(onClickLabel = "复制作品编号") {
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("RJ", code))
            copied = true
        }, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        AppGlyph(Glyph.Info, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("编号", Modifier.width(64.dp), style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(code, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary)
        AppGlyph(if (copied) Glyph.Check else Glyph.Copy, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
    }
}
