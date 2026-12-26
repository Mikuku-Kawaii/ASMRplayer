package com.asmrplayer.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.PlayerScreenState
import com.asmrplayer.android.data.QueueGroup

/** Keep the app's palette in light mode and when another preset is selected. */
@Composable
internal fun PlaylistSurface(content: @Composable () -> Unit) {
    val base = MaterialTheme.colorScheme
    val colors = remember(base) {
        if (base.background == ColorPreset.Wisteria.background) base.copy(
            background = Color(0xFF24232D), surfaceContainer = Color(0xFF2D2B36),
            surfaceContainerLowest = Color(0xFF1C1B24), surfaceContainerHigh = Color(0xFF353340),
            primary = Color(0xFFC0ACFF), primaryContainer = Color(0xFF3D3651),
            onSurface = Color(0xFFF5F3FC), onSurfaceVariant = Color(0xFFB5B0C4),
            outlineVariant = Color(0xFF484551)
        ) else base
    }
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), color = colors.background, contentColor = colors.onSurface) {
            content()
        }
    }
}

internal data class PlaylistInfo(val cover: LibraryAudio?, val playable: Int, val length: String?)

/** Resolve visibility before choosing cover art or showing the duration of any member. */
@Composable
internal fun rememberPlaylistInfo(group: QueueGroup, state: PlayerScreenState): PlaylistInfo =
    remember(group, state.lookup, state.showNsfw, state.includeUnrated) {
        var cover: LibraryAudio? = null
        var playable = 0
        var total = 0L
        var measured = 0
        group.ids().forEach { id ->
            val work = if (group.isWorks) state.lookup.byId[id] else state.lookup.forVersion(id)
            if (work == null || !visibleRating(work.rating, state)) return@forEach
            if (cover == null || (cover?.coverUri == null && work.coverUri != null)) cover = work
            if (group.isWorks) {
                // Site collections can fetch the chapter list on first play.
                playable++
            } else {
                val version = work.versions.firstOrNull { it.id == id && it.available } ?: return@forEach
                playable++
                version.durationMs?.takeIf { it > 0 }?.let { total += it; measured++ }
            }
        }
        val length = when {
            measured == 0 || measured != playable -> null
            total < 60_000 -> "${total / 1000} 秒"
            total < 3600_000 -> "${total / 60_000} 分"
            else -> "${total / 3600_000} 小时 ${total / 60_000 % 60} 分"
        }
        PlaylistInfo(cover, playable, length)
    }

internal fun QueueGroup.countLabel() = "${ids().size} " + if (isWorks) "部作品" else "首音轨"

@Composable
private fun PlaylistCover(group: QueueGroup, cover: LibraryAudio?, modifier: Modifier, hero: Boolean = false) {
    val c = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    Box(modifier) {
        Box(Modifier.matchParentSize().padding(horizontal = 14.dp).offset(y = (-9).dp)
            .background(lerp(c.background, c.onSurfaceVariant, .19f), shape))
        Box(Modifier.matchParentSize().padding(horizontal = 7.dp).offset(y = (-5).dp)
            .background(lerp(c.background, c.onSurfaceVariant, .38f), shape))
        // Only the front sleeve travels. The stack and play target stay on their own page.
        Box(Modifier.sharedPlaylistArtwork(group.id, hero).fillMaxSize()) {
            if (cover != null) {
                AudioArtwork(Modifier.fillMaxSize(), cover.coverUri, workId = cover.id, shape = shape)
            } else {
                Box(Modifier.fillMaxSize().background(c.surfaceContainerHigh, shape), contentAlignment = Alignment.Center) {
                    AppGlyph(Glyph.Queue, Modifier.fillMaxSize(.32f), c.primary)
                }
            }
        }
    }
}

@Composable
internal fun PlaylistTypes(works: Boolean, counts: Pair<Int, Int>, select: (Boolean) -> Unit) {
    val c = MaterialTheme.colorScheme
    val position = animateFloatAsState(if (works) 0f else 1f,
        if (LocalUiMotion.current) tween(230, easing = MotionEase) else snap(), label = "playlist tab")
    Row(Modifier.fillMaxWidth().background(c.surfaceContainerLowest, RoundedCornerShape(12.dp))
        .selectableGroup().padding(4.dp).drawBehind {
            val gap = 4.dp.toPx()
            val width = (size.width - gap).coerceAtLeast(0f) / 2
            val fraction = if (layoutDirection == LayoutDirection.Ltr) position.value else 1f - position.value
            drawRoundRect(c.primaryContainer, Offset((width + gap) * fraction, 0f),
                Size(width, size.height), CornerRadius(8.dp.toPx()))
        }, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (isWorks in listOf(true, false)) {
            val selected = works == isWorks
            val fg = motionColor(if (selected) c.primary else c.onSurfaceVariant)
            Row(Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
                .selectable(selected, role = Role.Tab, onClick = { select(isWorks) }).padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                Text(if (isWorks) "作品集" else "音轨歌单", color = fg, fontSize = 15.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, modifier = Modifier.weight(1f, fill = false))
                Text((if (isWorks) counts.first else counts.second).toString(), color = fg, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun PlayingBadge(visible: Boolean, content: @Composable () -> Unit) {
    if (!LocalUiMotion.current) {
        if (visible) content()
        return
    }
    AnimatedVisibility(visible,
        enter = fadeIn(tween(120)) + scaleIn(tween(200, easing = MotionEase), initialScale = .8f),
        exit = fadeOut(tween(110)) + scaleOut(tween(140), targetScale = .8f)) { content() }
}

@UnstableApi
@Composable
internal fun PlaylistQueueLink(state: PlayerScreenState, open: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    val work = state.currentWork?.takeIf { visibleRating(it.rating, state) }
    val playing = state.playRequested && !state.ended && state.index in state.queue.indices
    CardActions("当前队列", menu = { close ->
        CardAction("打开当前队列", close) { open("queue-current") }
        CardAction("打开播放器", close, state.queue.isNotEmpty()) { open("player") }
        CardAction("设置", close) { open("settings") }
    }) {
        Surface(onClick = { open("queue-current") }, shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, c.outlineVariant), color = c.surfaceContainer) {
            Row(Modifier.fillMaxWidth().padding(11.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (work != null) AudioArtwork(Modifier.size(48.dp), work.coverUri, workId = work.id, shape = RoundedCornerShape(10.dp))
                else Box(Modifier.size(48.dp).background(c.primaryContainer, RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center) { AppGlyph(Glyph.Queue, tint = c.primary) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("当前队列", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text("${state.queue.size} 首", Modifier.sizeMotion(), color = c.onSurfaceVariant, fontSize = 13.sp)
                    }
                    val status = when {
                        state.buffering -> "正在缓冲"
                        state.ended -> "已播放完"
                        playing -> "正在播放"
                        else -> "已暂停"
                    }
                    Text(if (state.queue.isEmpty()) "队列为空" else "$status · ${trackDisplayTitle(displayTitle(state))}",
                        color = c.onSurfaceVariant, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                PlayingBadge(playing) { AppGlyph(Glyph.Audio, Modifier.size(21.dp), c.primary) }
                AppGlyph(Glyph.ChevronRight, Modifier.size(18.dp), c.onSurfaceVariant)
            }
        }
    }
}

@UnstableApi
@Composable
internal fun PlaylistTile(group: QueueGroup, state: PlayerScreenState, playing: Boolean, modifier: Modifier,
    open: () -> Unit, play: (Boolean) -> Unit) {
    val c = MaterialTheme.colorScheme
    val info = rememberPlaylistInfo(group, state)
    val enabled = state.connected && info.playable > 0
    val playSource = remember { MutableInteractionSource() }
    CardActions(group.name, modifier = modifier, menu = { close ->
        CardAction("打开歌单", close, action = open)
        CardAction("播放歌单", close, enabled) { play(false) }
        CardAction("加入播放队列", close, enabled) { play(true) }
    }) {
        Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "打开歌单", onClick = open).padding(top = 10.dp)) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                PlaylistCover(group, info.cover, Modifier.fillMaxSize())
                PlayingBadge(playing) {
                    Box(Modifier.padding(8.dp).size(28.dp).background(Color(0xDB1C1B24), RoundedCornerShape(8.dp))
                        .semantics { stateDescription = "包含当前音轨" }, contentAlignment = Alignment.Center) {
                        AppGlyph(Glyph.Audio, Modifier.size(17.dp), Color(0xFFD0BDFF))
                    }
                }
                if (group.ids().isNotEmpty()) Box(Modifier.align(Alignment.BottomEnd).padding(7.dp).size(48.dp)
                    .pressMotion(playSource, .91f)
                    .clip(CircleShape).background(Color(0xC41C1B24)).semantics { contentDescription = "播放歌单 ${group.name}" }
                    .clickable(interactionSource = playSource, enabled = enabled, role = Role.Button) { play(false) }, contentAlignment = Alignment.Center) {
                    AppGlyph(Glyph.Play, Modifier.size(20.dp), Color.White.copy(alpha = if (enabled) 1f else .5f), filled = true)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(group.name, style = MaterialTheme.typography.titleSmall, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(group.countLabel(), color = c.onSurfaceVariant, fontSize = 13.sp)
        }
    }
}

@Composable
internal fun PlaylistHeader(group: QueueGroup, info: PlaylistInfo, countMissing: Boolean) {
    val c = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val small = maxWidth < 332.dp || LocalDensity.current.fontScale > 1.26f
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            PlaylistCover(group, info.cover, Modifier.size(if (small) 92.dp else 128.dp), hero = true)
            Column(Modifier.weight(1f).heroTitleMotion().sizeMotion(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AppGlyph(Glyph.Queue, Modifier.size(16.dp), c.primary)
                    Text(if (group.isWorks) "作品集" else "音轨歌单", color = c.primary, fontSize = 13.sp)
                }
                Text(group.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
                val unavailable = group.ids().size - info.playable
                val meta = buildString {
                    append(group.countLabel())
                    info.length?.let { append(" · $it") }
                    if (countMissing && unavailable > 0) append("\n$unavailable " + if (group.isWorks) "部暂不可用" else "首暂不可用")
                }
                Text(meta, color = c.onSurfaceVariant, fontSize = 13.sp, lineHeight = 20.sp)
            }
        }
    }
}

@Composable
internal fun PlaylistActions(empty: Boolean, canPlay: Boolean, busy: Boolean, editing: Boolean, itemName: String,
    play: () -> Unit, append: () -> Unit, add: () -> Unit, edit: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(11.dp)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 18.dp)) {
        val narrow = maxWidth < 328.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (empty) {
                val source = remember { MutableInteractionSource() }
                Button(add, Modifier.fillMaxWidth().heightIn(min = 48.dp).pressMotion(source), enabled = !busy,
                    interactionSource = source, shape = shape) {
                    AppGlyph(Glyph.Plus, Modifier.size(18.dp))
                    Text("添加$itemName")
                }
                return@Row
            }
            for (primary in listOf(true, false)) {
                val source = remember { MutableInteractionSource() }
                val title = if (primary) "播放全部" else "加入队列"
                val enabled = canPlay && !busy
                val fg = motionColor(if (!enabled) c.onSurface.copy(alpha = .38f) else if (primary) c.onPrimary else c.onSurface)
                Surface(onClick = if (primary) play else append, enabled = enabled, shape = shape,
                    interactionSource = source,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).pressMotion(source).semantics { if (narrow) contentDescription = title },
                    color = motionColor(if (enabled && primary) c.primary else c.surfaceContainerHigh), contentColor = fg,
                    border = if (primary) null else BorderStroke(1.dp, c.outlineVariant)) {
                    Row(Modifier.padding(6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically) {
                        AppGlyph(if (primary) Glyph.Play else Glyph.Sequence, Modifier.size(17.dp), filled = primary)
                        if (!narrow) Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            val addSource = remember { MutableInteractionSource() }
            val editSource = remember { MutableInteractionSource() }
            Surface(onClick = add, enabled = !busy, interactionSource = addSource,
                modifier = Modifier.size(48.dp).pressMotion(addSource, .92f).semantics { contentDescription = "添加$itemName" },
                shape = shape, color = c.background, border = BorderStroke(1.dp, c.outlineVariant)) {
                Box(contentAlignment = Alignment.Center) { AppGlyph(Glyph.Plus, Modifier.size(21.dp)) }
            }
            Surface(onClick = edit, enabled = !busy, interactionSource = editSource,
                modifier = Modifier.size(48.dp).pressMotion(editSource, .92f).semantics { contentDescription = if (editing) "完成" else "编辑" },
                shape = shape, color = motionColor(if (editing) c.primaryContainer else c.background), border = BorderStroke(1.dp, c.outlineVariant)) {
                Box(contentAlignment = Alignment.Center) {
                    if (editing) AppGlyph(Glyph.Check, Modifier.size(20.dp), c.primary)
                    else Canvas(Modifier.size(20.dp)) {
                        val unit = size.width / 24f
                        fun stroke(ax: Float, ay: Float, bx: Float, by: Float) =
                            drawLine(c.onSurface, Offset(ax*unit, ay*unit), Offset(bx*unit, by*unit), 1.8f*unit, StrokeCap.Round)
                        stroke(4f,16f,17f,3f); stroke(17f,3f,21f,7f); stroke(21f,7f,8f,20f)
                        stroke(8f,20f,3f,21f); stroke(3f,21f,4f,16f); stroke(14f,6f,18f,10f)
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlaylistMemberRow(
    index: Int, last: Int, work: LibraryAudio?, title: String, subtitle: String, duration: String?,
    current: Boolean, playing: Boolean, enabled: Boolean, editing: Boolean,
    modifier: Modifier, dragging: Boolean, target: Boolean,
    open: () -> Unit, menu: CardMenu, editTools: @Composable RowScope.() -> Unit
) {
    val c = MaterialTheme.colorScheme
    val top = if (index == 0) 14.dp else 0.dp
    val bottom = if (index == last) 14.dp else 0.dp
    val shape = RoundedCornerShape(top, top, bottom, bottom)
    var more by remember { mutableStateOf(false) }
    val bg = motionColor(when {
        dragging -> c.surfaceContainerHigh
        target || current -> c.primaryContainer
        else -> c.surfaceContainer
    })
    val ink = motionColor(if (current || target) c.primary else if (!enabled) c.onSurfaceVariant else c.onSurface)
    val scale = animateFloatAsState(if (dragging && LocalUiMotion.current) .975f else 1f,
        if (LocalUiMotion.current) tween(150, easing = MotionEase) else snap(), label = "playlist drag")
    val largeType = LocalDensity.current.fontScale > 1.32f
    CardActions(title, enabled = !editing, modifier = modifier, menu = menu) {
        Column(Modifier.fillMaxWidth().graphicsLayer { scaleX = scale.value; scaleY = scale.value }
            .clip(shape).background(if (dragging || target) c.primary else c.outlineVariant)
            .padding(start = 1.dp, end = 1.dp, top = if (index == 0) 1.dp else 0.dp, bottom = 1.dp)
            .clip(shape).background(bg)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 68.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable(enabled = enabled && !editing, role = Role.Button, onClick = open)
                    .heightIn(min = 68.dp).padding(start = 6.dp, top = 9.dp, bottom = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.widthIn(min = 23.dp), contentAlignment = Alignment.Center) {
                        if (playing) AppGlyph(Glyph.Audio, Modifier.size(17.dp).semantics { contentDescription = "正在播放" }, c.primary)
                        else Text((index + 1).toString().padStart(2, '0'), color = if (current) c.primary else c.onSurfaceVariant, fontSize = 12.sp)
                    }
                    if (!editing && !largeType) {
                        if (work != null) AudioArtwork(Modifier.size(40.dp), work.coverUri, workId = work.id, shape = RoundedCornerShape(8.dp))
                        else Box(Modifier.size(40.dp).background(c.surfaceContainerHigh, RoundedCornerShape(8.dp)),
                            contentAlignment = Alignment.Center) { AppGlyph(Glyph.FileAudio, Modifier.size(20.dp), c.onSurfaceVariant) }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(title, color = ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, lineHeight = 20.sp,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(subtitle, color = c.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (duration != null && !editing) Text(duration, fontSize = 12.sp, color = if (current) c.primary else c.onSurfaceVariant)
                }
                Row(Modifier.sizeMotion(), verticalAlignment = Alignment.CenterVertically) {
                    if (editing) editTools() else MotionIconButton({ more = true },
                        Modifier.size(48.dp).semantics { contentDescription = "更多操作 $title" }) {
                        AppGlyph(Glyph.More, Modifier.size(19.dp), c.onSurfaceVariant)
                    }
                }
            }
        }
    }
    if (more) PlayerSheet(title, { more = false }) { Column { menu { more = false } } }
}
