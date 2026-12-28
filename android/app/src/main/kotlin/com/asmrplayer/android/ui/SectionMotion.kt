package com.asmrplayer.android.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

private const val SectionMillis = 220

/** Change the body, keeping its tabs, scroll owner and surrounding controls stationary. */
@Composable
internal fun <T> SectionMotion(
    selected: T,
    modifier: Modifier = Modifier,
    order: (T) -> Int,
    content: @Composable (T) -> Unit,
) {
    val motion = LocalUiMotion.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val travel = with(LocalDensity.current) { 22.dp.roundToPx() } * if (rtl) -1 else 1
    AnimatedContent(selected, modifier.clipToBounds(), contentAlignment = Alignment.TopStart,
        transitionSpec = {
            if (!motion) (EnterTransition.None togetherWith ExitTransition.None).using(null)
            else {
                val direction = if (order(targetState) < order(initialState)) -1 else 1
                val enter = slideInHorizontally(tween(SectionMillis, easing = MotionEase)) { travel * direction } +
                    fadeIn(tween(170, delayMillis = 30))
                val exit = slideOutHorizontally(tween(170, easing = MotionEase)) { -travel * direction / 2 } +
                    fadeOut(tween(115))
                (enter togetherWith exit).using(SizeTransform { _, _ -> tween(SectionMillis, easing = MotionEase) })
            }
        }, label = "section change") { page ->
        // The old body is for drawing only, including when a gesture reverses the transition.
        val current = page == selected
        CompositionLocalProvider(LocalRouteActive provides (current && LocalRouteActive.current),
            LocalSharedArtworkEnabled provides (current && LocalSharedArtworkEnabled.current)) {
            Box(Modifier.inactivePage(!current)) { content(page) }
        }
    }
}

/**
 * For one lazy container with a fixed header and changing rows, share one progress value.
 * Newly composed rows during normal scrolling never start their own entrance animation.
 */
@Composable
internal fun Modifier.sectionEntrance(selection: Any?, index: Int): Modifier {
    val enabled = LocalUiMotion.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var previous by remember { mutableStateOf(selection to index) }
    val direction = remember(selection) { index.compareTo(previous.second) }
    var entering by remember(selection, enabled) { mutableStateOf(enabled && previous.first != selection) }
    // A discovery tab can change long before the new results arrive.
    SideEffect { if (previous.first != selection) previous = selection to index }
    if (!entering) return this
    val progress = remember(selection) { Animatable(0f) }
    LaunchedEffect(progress) {
        progress.animateTo(1f, tween(SectionMillis, easing = MotionEase))
        entering = false
    }
    return graphicsLayer {
        val remaining = 1f - progress.value
        alpha = 1f - .78f * remaining
        if (direction == 0) translationY = 10.dp.toPx() * remaining
        else translationX = 18.dp.toPx() * direction * remaining * if (rtl) -1 else 1
    }
}

internal fun LazyListScope.sectionItem(entrance: Modifier = Modifier, key: Any? = null, content: @Composable () -> Unit) {
    item(key = key) {
        // Only stable identities can move when a neighbouring section expands or collapses.
        val movement = if (key != null && LocalUiMotion.current) Modifier.animateItem(
            fadeInSpec = tween(170), placementSpec = tween(SectionMillis, easing = MotionEase), fadeOutSpec = tween(115)
        ) else Modifier
        Column(movement.then(entrance)) { content() }
    }
}

/** Draw the indicator behind the existing tap targets, without remeasuring the labels. */
@Composable
internal fun Modifier.segmentIndicator(index: Int, count: Int): Modifier {
    if (index < 0 || count == 0) return this
    val position = animateFloatAsState(index.toFloat(),
        if (LocalUiMotion.current) tween(SectionMillis, easing = MotionEase) else snap(), label = "preference glide")
    val color = MaterialTheme.colorScheme.primaryContainer
    return drawBehind {
        val width = size.width / count
        val x = if (layoutDirection == LayoutDirection.Ltr) position.value else count - 1 - position.value
        drawRoundRect(color, Offset(x * width, 0f), Size(width, size.height), CornerRadius(12.dp.toPx()))
    }
}
