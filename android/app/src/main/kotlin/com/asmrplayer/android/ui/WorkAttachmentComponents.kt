package com.asmrplayer.android.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.asmrplayer.android.data.DownloadTask
import com.asmrplayer.android.data.RemoteAsset
import com.asmrplayer.android.data.WorkAsset
import com.asmrplayer.android.library.LibraryIndex
import com.asmrplayer.android.online.OnlineFile
import kotlinx.coroutines.CancellationException

internal data class DetailAttachment(
    val id: String, val path: String, val title: String, val format: String, val bytes: Long?,
    val local: WorkAsset?, val remote: OnlineFile?, val reference: RemoteAsset?,
) {
    val available get() = local?.available == true
    val picture get() = !LibraryIndex.isVideoFormat(format) &&
        (format.lowercase() in LibraryIndex.imageExtensions || remote?.kind == "image" || reference?.kind == "image")
    val uri get() = local?.takeIf { it.available }?.uri ?: remote?.let { it.downloadUrl ?: it.streamUrl }
    val downloadable get() = remote != null || reference != null
}

internal fun detailAttachments(workId: String, local: List<WorkAsset>, remote: List<OnlineFile>, references: List<RemoteAsset>): List<DetailAttachment> {
    val locals = local.groupBy { it.relativePath }.mapValues { (_, files) -> files.firstOrNull { it.available } ?: files.first() }
    val refs = references.filter { it.kind != "cover" }.associateBy { it.relativePath }
    val files = remote.filter { it.kind != "audio" }.associateBy { it.path }
    return (files.keys + refs.keys + locals.keys).map { path ->
        val file = files[path]
        val ref = refs[path]
        val saved = locals[path]
        DetailAttachment(ref?.id ?: file?.let { LibraryIndex.id(workId, "asset", it.id, it.path) } ?: saved!!.id,
            path, file?.title ?: path.substringAfterLast('/'),
            file?.format ?: ref?.format ?: saved!!.format, file?.bytes ?: ref?.byteSize, saved, file, ref)
    }
}

@Composable
internal fun AttachmentHeading(title: String, count: String, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 8.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        if (count.isNotEmpty()) Text(count, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        trailing()
    }
}

@Composable
internal fun AttachmentCover(uri: String, workId: String, preview: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 8.dp)
        .clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow)
        .clickable(onClickLabel = "预览作品封面", onClick = preview).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AudioArtwork(Modifier.size(72.dp), uri, workId = workId, shape = RoundedCornerShape(12.dp))
        Text("作品封面", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        AppGlyph(Glyph.Expand, Modifier.padding(end = 10.dp).size(18.dp), MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun AttachmentImageCard(
    entry: DetailAttachment, task: DownloadTask?, busy: Boolean, modifier: Modifier = Modifier,
    resolve: suspend (RemoteAsset) -> String, preview: (String) -> Unit, download: () -> Unit, info: () -> Unit,
) {
    val active = LocalRouteActive.current
    var resolved by remember(entry.id, entry.uri, entry.reference) { mutableStateOf(entry.uri) }
    var resolving by remember(entry.id) { mutableStateOf(false) }
    var attempt by remember(entry.id) { mutableIntStateOf(0) }
    LaunchedEffect(entry.id, entry.uri, entry.reference, active, attempt) {
        resolved = entry.uri
        if (resolved == null && entry.reference != null && active) {
            resolving = true
            try { resolved = resolve(entry.reference) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { resolved = null }
            finally { resolving = false }
        }
    }
    val artwork = rememberArtwork(resolved, thumbnailEdge = 384)
    val colors = MaterialTheme.colorScheme
    CardActions(entry.title, modifier = modifier, menu = { close ->
        CardAction("文件信息", close) { info() }
        CardAction("查看图片", close, resolved != null) { resolved?.let(preview) }
    }) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainerLow)
            .clickable(enabled = resolved != null || entry.reference != null, onClickLabel = "预览图片 ${entry.title}") {
                resolved?.let(preview) ?: run { attempt++ }
            }.padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(72.dp).clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainerHigh),
                contentAlignment = Alignment.Center) {
                artwork.image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                    ?: if (resolving || artwork.loading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    else AppGlyph(Glyph.FileImage, tint = colors.onSurfaceVariant)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(entry.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(attachmentMetadata(entry), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                if (artwork.image == null && !resolving && !artwork.loading) {
                    Text(if (resolved != null) "点击查看原图" else if (entry.reference != null) "点击重试" else "图片不可用",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            if (entry.downloadable && !entry.available) AttachmentDownloadButton(entry, task, busy, download)
            else if (resolved != null) AppGlyph(Glyph.Expand, Modifier.padding(end = 10.dp).size(18.dp), colors.onSurfaceVariant)
        }
    }
}

internal fun attachmentMetadata(entry: DetailAttachment): String = buildString {
    append(entry.format.uppercase())
    entry.bytes?.let { append(" · "); append(byteSize(it)) }
}

@Composable
internal fun AttachmentDownloadButton(entry: DetailAttachment, task: DownloadTask?, busy: Boolean, download: () -> Unit) {
    if (entry.available || !entry.downloadable) {
        val label = if (entry.available) "已保存" else "不可用"
        Box(Modifier.size(48.dp).semantics { contentDescription = "$label ${entry.title}" },
            contentAlignment = Alignment.Center) {
            AppGlyph(if (entry.available) Glyph.CircleCheck else Glyph.Warning, Modifier.size(20.dp),
                MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else {
        AttachmentDownloadIcon(entry.title, task, busy, download)
    }
}

@Composable
internal fun AttachmentDownloadIcon(title: String, task: DownloadTask?, busy: Boolean, download: () -> Unit,
    defaultLabel: String = "下载 $title") {
    val state = task?.state
    val running = state == "QUEUED" || state == "DOWNLOADING" || state == "VERIFYING"
    val (label, icon) = when (state) {
        "QUEUED" -> "等待中 $title" to Glyph.Clock
        "VERIFYING" -> "校验中 $title" to Glyph.ShieldCheck
        "DOWNLOADING" -> "下载中 $title" to Glyph.Download
        "FAILED" -> "重试 $title" to Glyph.Refresh
        "PAUSED" -> "继续 $title" to Glyph.Play
        else -> defaultLabel to Glyph.Download
    }
    MotionIconButton(download, Modifier.size(48.dp).semantics { contentDescription = label },
        enabled = !busy && !running) {
        if (state == "DOWNLOADING") {
            val total = task.totalBytes ?: 0L
            if (total > 0) CircularProgressIndicator(
                progress = { (task.downloadedBytes.toFloat() / total).coerceIn(0f, 1f) },
                modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            else CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        } else {
            val colors = MaterialTheme.colorScheme
            AppGlyph(icon, Modifier.size(21.dp), if (running) colors.onSurfaceVariant
                else if (busy) LocalContentColor.current else colors.primary)
        }
    }
}

@Composable
internal fun AttachmentFileRow(entry: DetailAttachment, task: DownloadTask?, busy: Boolean, download: () -> Unit,
    previewSubtitle: () -> Unit, menu: CardMenu) {
    CardActions(entry.title, menu = menu) {
        Column {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppGlyph(if (entry.format.lowercase() in LibraryIndex.subtitleExtensions) Glyph.Captions
                    else if (entry.format.equals("pdf", true)) Glyph.Book else Glyph.Details,
                    Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(entry.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    MaintenanceHint(attachmentMetadata(entry))
                    if (LibraryIndex.isVideoFormat(entry.format)) MaintenanceHint("暂不支持预览")
                    else if (!entry.available && !entry.downloadable) MaintenanceHint("文件不可用")
                }
                if (entry.available && entry.format.lowercase() in LibraryIndex.subtitleExtensions) {
                    MotionTextButton(previewSubtitle, enabled = !busy) { Text("预览") }
                } else AttachmentDownloadButton(entry, task, busy, download)
                var more by remember { mutableStateOf(false) }
                GlyphButton(Glyph.More, "附件操作 ${entry.title}", { more = true })
                if (more) PlayerSheet("附件操作", { more = false }) { Column { menu { more = false } } }
            }
        }
    }
}
