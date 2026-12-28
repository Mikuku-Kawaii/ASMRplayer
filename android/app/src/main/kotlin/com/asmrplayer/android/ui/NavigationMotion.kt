package com.asmrplayer.android.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.*
import kotlin.math.roundToInt

internal val MotionEase = CubicBezierEasing(.2f, 0f, 0f, 1f)
internal val LocalRouteActive = compositionLocalOf { true }
internal val LocalSharedArtworkEnabled = compositionLocalOf { true }
internal data class MotionDestination(val route: String?, val depth: Int)

private class RouteLayer(val destination: MotionDestination, initial: Float) {
    val progress = Animatable(initial)
    // Keep coordinates only for mounted tiles. Scrolling never writes Compose state.
    val tiles = mutableMapOf<String, LayoutCoordinates>()
}

// Used only when a different destination is requested. Committing a route must not
// invalidate the entire host again on the first frame of its animation.
private class RouteHistory(var active: RouteLayer, var previous: RouteLayer? = null)

private val LocalRouteLayer = compositionLocalOf<RouteLayer?> { null }
private val LocalUnderlay = compositionLocalOf<RouteLayer?> { null }

/** Only the upper page moves. Reversing reuses its current progress and the two mounted pages. */
@Composable
internal fun RouteMotionHost(destination: MotionDestination, modifier: Modifier = Modifier,
    content: @Composable (MotionDestination) -> Unit) {
    val motion = LocalUiMotion.current
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1f else 1f
    val history = remember { RouteHistory(RouteLayer(destination, 1f)) }
    val target = remember(destination.route) {
        history.active.takeIf { it.destination.route == destination.route }
            ?: history.previous?.takeIf { it.destination.route == destination.route }
            ?: RouteLayer(destination, if (motion && destination.depth >= history.active.destination.depth) 0f else 1f)
    }
    var departing by remember(target) { mutableStateOf(history.active.takeUnless { it == target }) }
    val outgoing = departing
    val forward = outgoing == null || destination.depth >= outgoing.destination.depth
    val top = if (forward) target else requireNotNull(outgoing)
    val bottom = if (forward) outgoing else target
    val route = top.destination.route
    val player = route == "player" || route == "player-queue"
    val cover = route?.startsWith("audio:") == true || route?.startsWith("online:") == true ||
        route?.startsWith("queue-group:") == true
    SideEffect {
        history.previous = outgoing
        history.active = target
    }
    LaunchedEffect(target, motion) {
        if (bottom != null && motion) {
            bottom.progress.snapTo(1f)
            val duration = if (!forward) 180 else if (cover || player) 240 else 210
            top.progress.animateTo(if (forward) 1f else 0f, tween(duration, easing = MotionEase))
        } else target.progress.snapTo(1f)
        departing = null
    }
    // Hit test the destination first even on back. Replay only the departing page above
    // it in draw order, so a second tap can reverse an unfinished pop immediately.
    val exitLayer = if (motion && !forward) rememberGraphicsLayer() else null
    val overlay = if (exitLayer == null) Modifier else Modifier.drawWithContent {
        drawContent()
        drawLayer(exitLayer)
    }
    Box(modifier.clipToBounds().then(overlay)) {
        val layers = if (motion && outgoing != null) listOf(outgoing, target) else listOf(target)
        // A completed back navigation creates a fresh layer. Its saveable state must
        // still use the same route key for text fields, selected tabs and scroll offsets.
        for (layer in layers) key(layer.destination.route) {
            val active = layer == target
            val upper = layer == top && motion && bottom != null
            CompositionLocalProvider(LocalRouteLayer provides layer, LocalRouteActive provides active,
                LocalUnderlay provides if (upper) bottom else null) {
                val transition = if (!upper) Modifier else Modifier.graphicsLayer {
                    val value = layer.progress.value
                    alpha = value
                    if (player) translationY = (1f - value) * 32.dp.toPx()
                    else if (!cover) translationX = (1f - value) * 18.dp.toPx() * direction
                }
                val capture = if (exitLayer == null || active) Modifier else Modifier.drawWithContent {
                    exitLayer.record { this@drawWithContent.drawContent() }
                }
                Box(Modifier.fillMaxSize().then(capture).then(transition).background(MaterialTheme.colorScheme.background)
                    .inactivePage(!active), contentAlignment = Alignment.TopCenter) {
                    content(layer.destination)
                }
            }
        }
    }
}

/** No invisible/outgoing controls in accessibility or hit testing during a reversed transition. */
internal fun Modifier.inactivePage(inactive: Boolean): Modifier = if (!inactive) this else
    clearAndSetSemantics { }.pointerInput(Unit) {
        awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
    }

/** Freeze the departing detail view while its model is released or reused by the destination. */
@Composable
internal fun <T> routeSnapshot(value: T): T {
    val active = LocalRouteActive.current
    var last by remember { mutableStateOf(value, referentialEqualityPolicy()) }
    SideEffect { if (active) last = value }
    return if (active) value else last
}

@Composable
internal fun Modifier.sharedWorkArtwork(workId: String?, hero: Boolean = false): Modifier =
    if (workId == null) this else sharedArtwork("work-cover:$workId", hero, 16.dp, 0.dp)

@Composable
internal fun Modifier.sharedPlaylistArtwork(id: String, hero: Boolean = false): Modifier =
    sharedArtwork("playlist-cover:$id", hero, 14.dp, 14.dp)

/** Animate just the matching cover, in its own layer below the title and toolbar. */
@Composable
private fun Modifier.sharedArtwork(key: String, hero: Boolean, tileRadius: Dp, heroRadius: Dp): Modifier {
    val layer = LocalRouteLayer.current ?: return this
    if (!LocalUiMotion.current || !LocalSharedArtworkEnabled.current) return this
    val below = LocalUnderlay.current
    if (below == null) {
        if (hero) return this
        DisposableEffect(layer, key) { onDispose { layer.tiles.remove(key) } }
        return onPlaced { layer.tiles[key] = it }
    }
    var bounds by remember(key, below) { mutableStateOf<Pair<Rect, Rect>?>(null) }
    return onGloballyPositioned { here ->
        if (bounds != null) return@onGloballyPositioned
        val tile = below.tiles[key]?.takeIf { it.isAttached } ?: return@onGloballyPositioned
        fun LayoutCoordinates.rect() = Rect(positionInRoot(), Size(size.width.toFloat(), size.height.toFloat()))
        bounds = tile.rect() to here.rect()
    }.graphicsLayer {
        val (from, to) = bounds ?: return@graphicsLayer
        if (to.isEmpty || from.isEmpty) return@graphicsLayer
        val remaining = 1f - layer.progress.value
        transformOrigin = TransformOrigin(0f, 0f)
        translationX = (from.left - to.left) * remaining
        translationY = (from.top - to.top) * remaining
        scaleX = 1f + (from.width / to.width - 1f) * remaining
        scaleY = 1f + (from.height / to.height - 1f) * remaining
        val radius = heroRadius + (tileRadius - heroRadius) * remaining
        clip = radius > 0.dp
        shape = RoundedCornerShape(radius / scaleX.coerceAtLeast(.1f))
    }
}

@Composable
internal fun Modifier.heroTitleMotion(): Modifier {
    val layer = LocalRouteLayer.current ?: return this
    if (LocalUnderlay.current == null || !LocalUiMotion.current) return this
    return graphicsLayer {
        val value = layer.progress.value
        translationY = (1f - value) * 8.dp.toPx()
    }
}

/** The mini player is always the first child: navigation changes never recreate its host.
 * Measure the controls at full size, animate only the space and placement around them. */
@Composable
internal fun PlayerDockLayout(navigationVisible: Boolean, horizontal: Boolean, modifier: Modifier = Modifier,
    player: @Composable () -> Unit, navigation: @Composable () -> Unit) {
    val motion = LocalUiMotion.current
    val fraction = animateFloatAsState(if (navigationVisible) 1f else 0f,
        if (motion) tween(280, easing = MotionEase) else snap(), label = "dock navigation space")
    Layout(modifier = modifier.clipToBounds(), content = {
        Box { player() }
        Box(Modifier.inactivePage(!navigationVisible)) { navigation() }
    }) { children, constraints ->
        val progress = fraction.value
        val width = constraints.maxWidth
        val gap = (if (horizontal) 16.dp else 12.dp).roundToPx()
        val navWidth = if (horizontal) ((width - gap) * .58f).roundToInt() else width
        val playerWidth = if (horizontal) (width - (navWidth + gap) * progress).roundToInt() else width
        val mini = children[0].measure(constraints.copy(minWidth = playerWidth, maxWidth = playerWidth, minHeight = 0))
        val nav = children[1].measure(constraints.copy(minWidth = navWidth, maxWidth = navWidth, minHeight = 0))
        val height = if (horizontal) maxOf(mini.height, nav.height) else mini.height + ((nav.height + gap) * progress).roundToInt()
        layout(width, height) {
            mini.placeRelative(0, height - mini.height - if (horizontal) 0 else ((nav.height + gap) * progress).roundToInt())
            if (progress > 0f) nav.placeRelativeWithLayer(if (horizontal) playerWidth + gap else 0,
                if (horizontal) height - nav.height else mini.height + gap) { alpha = progress }
        }
    }
}
