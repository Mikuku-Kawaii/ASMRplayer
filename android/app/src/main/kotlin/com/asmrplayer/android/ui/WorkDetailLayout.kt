package com.asmrplayer.android.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sign

private const val TabsIndex = 2 // work-heading, work-actions, work-tabs
private val workPages = listOf("tracks", "info", "assets")

/** Keep the header at the same offset across tabs, retaining deep positions only while pinned. */
internal class WorkTabScroll(private val list: LazyListState) {
    private val positions = mutableMapOf<String, Pair<Int, Int>>()
    var width = 1
    var drag by mutableFloatStateOf(0f)
    var tailPx by mutableIntStateOf(0)
        private set

    fun switch(from: String, to: String) {
        drag = 0f
        if (from == to) return
        val first = list.firstVisibleItemIndex
        val offset = list.firstVisibleItemScrollOffset
        val target = if (first >= TabsIndex) {
            positions[from] = first to offset
            positions[to] ?: (TabsIndex to 0)
        } else first to offset
        // A short destination would otherwise pull the list back before the next layout.
        tailPx = if (first > 0 || offset > 0) list.layoutInfo.viewportSize.height else 0
        list.requestScrollToItem(target.first, target.second)
    }

    fun resetDirectory() {
        positions.remove("tracks")
        if (list.firstVisibleItemIndex >= TabsIndex) list.requestScrollToItem(TabsIndex)
    }

    fun trimTail() {
        if (tailPx == 0) return
        val layout = list.layoutInfo
        val end = layout.visibleItemsInfo.lastOrNull { it.index == layout.totalItemsCount - 2 }
        tailPx = if (end == null) 0 else
            (layout.viewportSize.height - layout.afterContentPadding - end.offset - end.size).coerceAtLeast(0)
    }
}

/** Horizontal drags use the same scroll anchors as tab taps. The list owns vertical drags. */
@Composable
internal fun Modifier.workPageSwipe(page: String, scroll: WorkTabScroll, select: (String) -> Unit): Modifier {
    val index = workPages.indexOf(page)
    val fling = with(LocalDensity.current) { 650.dp.toPx() }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val gesture = rememberDraggableState { dx ->
        val min = if (index == 0) 0f else -1f
        val max = if (index == workPages.lastIndex) 0f else 1f
        scroll.drag = (scroll.drag - dx / scroll.width).coerceIn(min, max)
    }
    return onSizeChanged { scroll.width = it.width.coerceAtLeast(1) }
        .draggable(gesture, Orientation.Horizontal, enabled = LocalRouteActive.current,
            reverseDirection = rtl, onDragStopped = { velocity ->
                val distance = scroll.drag
                scroll.drag = 0f
                val committed = if (abs(velocity) > fling)
                    abs(distance) > .025f && distance * velocity < 0 else abs(distance) >= .18f
                if (committed) workPages.getOrNull(index + distance.sign.toInt())?.let(select)
            })
}

@Composable
internal fun rememberWorkTabScroll(list: LazyListState, page: String): WorkTabScroll {
    val scroll = remember(list) { WorkTabScroll(list) }
    LaunchedEffect(page) {
        if (scroll.tailPx > 0) {
            withFrameNanos { }
            scroll.trimTail()
        }
    }
    return scroll
}

internal fun LazyListScope.workTabTail(scroll: WorkTabScroll) {
    if (scroll.tailPx > 0) item(key = "work-tab-tail") {
        Spacer(Modifier.height(with(LocalDensity.current) { scroll.tailPx.toDp() }))
    }
}

/** The cover sits behind the status bar. Only the transparent part of the list scrolls over it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WorkDetailLayout(
    title: String, cover: String?, workId: String, voices: List<String>, circle: String,
    list: LazyListState, bottom: Dp, back: () -> Unit, workActions: CardMenu,
    coverVisible: (Boolean) -> Unit,
    actions: @Composable () -> Unit, tabs: @Composable () -> Unit, modifier: Modifier = Modifier,
    content: LazyListScope.(narrow: Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val active = LocalRouteActive.current
    var zoom by remember(workId) { mutableStateOf(false) }
    var menu by remember(workId) { mutableStateOf(false) }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val top = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()
        val toolbar = top + 56.dp
        val overlap = 34.dp
        val usableHeight = (maxHeight - bottom).coerceAtLeast(0.dp)
        val coverHeight = (maxWidth * .75f).coerceAtMost(usableHeight * .52f).coerceAtLeast(toolbar + overlap + 60.dp)
        val visibleArt = coverHeight - toolbar - overlap
        val density = LocalDensity.current
        val limit = with(density) { visibleArt.roundToPx() }
        val compact by remember(list, limit) {
            derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset >= limit }
        }
        LaunchedEffect(compact, active) { if (active) coverVisible(!compact) }
        val motion = LocalUiMotion.current
        val artwork = if (!compact) rememberArtwork(cover, highResolution = true, workId = workId,
            progressive = motion) else null
        val image = artwork?.image ?: artwork?.softPreview
        val heightPx = with(density) { coverHeight.roundToPx() }
        val widthPx = constraints.maxWidth
        val crop = image?.let {
            val scale = maxOf(widthPx.toFloat() / it.width, heightPx.toFloat() / it.height)
            IntSize((it.width * scale).roundToInt(), (it.height * scale).roundToInt())
        }
        val expansion = if (crop == null) 0f else crop.height - heightPx + with(density) { overlap.toPx() }
        val space = with(density) { (usableHeight - coverHeight + overlap - 64.dp).toPx() }
        val travel = minOf(expansion, space.coerceAtLeast(0f))
        val pull = remember(list, workId, travel, motion) { WorkCoverPull(list, travel, motion) }
        if (!compact) {
            val pulling by remember(pull) { derivedStateOf { pull.offset > 0f } }
            val extension = if (pulling) with(density) { travel.toDp() } else 0.dp
            Box(Modifier.fillMaxWidth().height(coverHeight + extension).graphicsLayer {
                translationY = -list.firstVisibleItemScrollOffset.toFloat()
            }.sharedWorkArtwork(workId, hero = true)) {
                if (artwork != null && crop != null)
                    WorkCoverImage(artwork, crop, heightPx, pull, Modifier.matchParentSize())
                else AudioArtwork(Modifier.matchParentSize(), cover, workId = workId,
                    shape = RectangleShape, source = artwork)
            }
        }
        val narrow = maxWidth <= 375.dp
        LazyColumn(Modifier.fillMaxSize().padding(top = toolbar).nestedScroll(pull)
            .graphicsLayer { translationY = pull.offset }, state = list,
            // Rows pass behind the glass while scrolling. The final row still clears the dock.
            contentPadding = PaddingValues(bottom = bottom + 12.dp)) {
            item(key = "work-heading") {
                CardActions(title, menu = workActions) {
                    Column {
                        Box(Modifier.fillMaxWidth().height(visibleArt)
                            .clickable(onClickLabel = "查看作品封面") { zoom = true }
                            .semantics { contentDescription = "查看作品封面" })
                        WorkTitle(title, voices, circle, narrow)
                    }
                }
            }
            item(key = "work-actions") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)
                    .padding(top = 14.dp, bottom = if (narrow) 0.dp else 6.dp).heroTitleMotion()) { actions() }
            }
            stickyHeader(key = "work-tabs") {
                Column(Modifier.fillMaxWidth().background(colors.background)
                    .padding(horizontal = if (narrow) 16.dp else 20.dp)) { tabs() }
            }
            content(narrow)
        }
        WorkTopBar(title, compact, top, back) { menu = true }
    }
    if (zoom) FullscreenArtwork(cover, workId = workId) { zoom = false }
    if (menu) PlayerSheet("作品操作", { menu = false }) { Column { workActions { menu = false } } }
}

@Composable
private fun WorkTopBar(title: String, compact: Boolean, top: Dp, back: () -> Unit, more: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val reveal by animateFloatAsState(if (compact) 1f else 0f,
        if (LocalUiMotion.current) tween(170, easing = MotionEase) else snap(), label = "work header")
    val foreground = lerp(Color.White, colors.onSurface, reveal)
    val button = colors.scrim.copy(alpha = .38f * (1 - reveal))
    @Composable fun action(icon: Glyph, name: String, click: () -> Unit) {
        MotionIconButton(click, Modifier.size(48.dp).semantics { contentDescription = name }) {
            Box(Modifier.size(40.dp).background(button, CircleShape), contentAlignment = Alignment.Center) {
                AppGlyph(icon, Modifier.size(23.dp), foreground)
            }
        }
    }
    Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(
        colors.scrim.copy(alpha = .55f), Color.Transparent))).background(colors.background.copy(alpha = reveal))
        .padding(top = top).height(56.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        action(Glyph.ArrowLeft, "返回", back)
        Text(title, Modifier.weight(1f).padding(horizontal = 6.dp).graphicsLayer {
            alpha = reveal
            translationY = (1 - reveal) * 6.dp.toPx()
        }.then(if (compact) Modifier.semantics { heading() } else Modifier.clearAndSetSemantics {}),
            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
        action(Glyph.More, "作品操作", more)
    }
}

@Composable
private fun WorkTitle(title: String, voices: List<String>, circle: String, narrow: Boolean) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    var full by rememberSaveable(title) { mutableStateOf(false) }
    // Only split an explicit subtitle. Brackets and spaces can be part of the work name.
    val parts = remember(title) { title.trim().split('\n', limit = 2) }
    val credit = remember(voices, circle) {
        listOfNotNull(voices.filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }?.joinToString("、", "CV  "),
            circle.takeIf { it.isNotBlank() }).joinToString("  ·  ")
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
        .background(colors.background).clickable(onClickLabel = "查看完整标题") { full = true }
        .padding(horizontal = 20.dp).padding(top = if (narrow) 12.dp else 16.dp)
        .heightIn(min = 36.dp).heroTitleMotion()) {
        Text(parts.first().trimEnd(), Modifier.semantics { heading() },
            style = if (narrow) type.headlineSmall else type.headlineMedium, fontWeight = FontWeight.Bold,
            maxLines = if (parts.size > 1) 2 else 3, overflow = TextOverflow.Ellipsis)
        parts.getOrNull(1)?.let {
            Text(it.trim(), Modifier.padding(top = 2.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = type.bodyLarge.copy(fontSize = if (narrow) 15.sp else 16.sp))
        }
        if (credit.isNotEmpty()) Text(credit, Modifier.padding(top = 6.dp), maxLines = 1,
            overflow = TextOverflow.Ellipsis, style = type.bodyMedium, color = colors.onSurfaceVariant)
    }
    if (full) PlayerSheet("作品详情", { full = false }) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(title, style = type.titleLarge)
                if (credit.isNotEmpty()) Text(credit, style = type.bodyLarge, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun WorkTabs(page: String, trackLabel: String, scroll: WorkTabScroll? = null, select: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val labels = listOf(trackLabel, "介绍", "附件")
    val index = workPages.indexOf(page).coerceAtLeast(0)
    val centers = remember { mutableStateListOf(0f, 0f, 0f) }
    val drag = scroll?.drag ?: 0f
    val position = animateFloatAsState(index + (drag * 2f).coerceIn(-1f, 1f),
        if (LocalUiMotion.current && drag == 0f) tween(220, easing = MotionEase) else snap(), label = "work tab")
    val large = LocalDensity.current.fontScale > 1.3f
    Row(Modifier.fillMaxWidth().selectableGroup().drawBehind {
        drawLine(colors.outlineVariant, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
        val left = floor(position.value).toInt().coerceIn(0, centers.lastIndex)
        val x = androidx.compose.ui.util.lerp(centers[left], centers[(left+1).coerceAtMost(centers.lastIndex)], position.value - left)
        drawRoundRect(colors.primary, Offset(x - 14.dp.toPx(), size.height - 3.dp.toPx()),
            Size(28.dp.toPx(), 3.dp.toPx()), CornerRadius(2.dp.toPx()))
    }, horizontalArrangement = Arrangement.spacedBy(if (large) 10.dp else 28.dp)) {
        workPages.forEachIndexed { i, key ->
            val selected = i == index
            val interaction = remember { MutableInteractionSource() }
            Box((if (large) Modifier.weight(if (i == 0) 1.6f else 1f) else Modifier)
                .onPlaced { centers[i] = it.positionInParent().x + it.size.width / 2f }
                .clip(RoundedCornerShape(8.dp)).pressMotion(interaction)
                .selectable(selected, interaction, ripple(), role = Role.Tab) { if (!selected) select(key) }
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp), contentAlignment = Alignment.Center) {
                Text(labels[i], style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp),
                    color = motionColor(if (selected) colors.primary else colors.onSurfaceVariant),
                    fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
