package com.asmrplayer.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity

/** Only the list's top overscroll uncovers the bottom of the artwork. Flinging to the
 * top never opens it. An upward drag first closes the reveal and then scrolls normally. */
internal class WorkCoverPull(
    private val list: LazyListState, val limit: Float, private val motion: Boolean,
) : NestedScrollConnection {
    var offset by mutableFloatStateOf(0f)
        private set

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || limit <= 0f) return Offset.Zero
        if (available.y > 0f && !list.canScrollBackward) return reveal(available.y)
        if (available.y >= 0f || offset <= 0f) return Offset.Zero
        val consumed = maxOf(available.y, -offset)
        offset += consumed
        return Offset(0f, consumed)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
        if (source == NestedScrollSource.UserInput && available.y > 0f && limit > 0f && !list.canScrollBackward)
            reveal(available.y) else Offset.Zero

    private fun reveal(dy: Float): Offset {
        offset = (offset + dy * .72f).coerceAtMost(limit)
        return Offset(0f, dy)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (offset <= 0f) return Velocity.Zero
        if (motion) animate(offset, 0f, animationSpec = tween(230, easing = MotionEase)) { value, _ ->
            offset = value
        }
        offset = 0f
        return Velocity(0f, available.y)
    }
}

/** Center both layers in the growing frame. The minimum zoom keeps the status bar
 * and the entire overlap behind the rounded title covered, even on wide images. */
@Composable
internal fun WorkCoverImage(
    artwork: ArtworkState, crop: IntSize, originalHeight: Int,
    pull: WorkCoverPull, modifier: Modifier,
) {
    val preview = artwork.softPreview
    val sharp = artwork.image
    val clarity = remember(preview) { Animatable(if (preview == null) 1f else 0f) }
    if (preview != null && sharp != null) LaunchedEffect(preview, sharp) {
        clarity.animateTo(1f, tween(240, easing = MotionEase))
    }
    Canvas(modifier) {
        val reveal = pull.offset
        val frameHeight = originalHeight + reveal
        val zoom = maxOf(frameHeight / crop.height, 1f + (.32f * reveal / crop.height).coerceAtMost(.12f))
        val left = (size.width - crop.width * zoom) / 2f
        val top = (frameHeight - crop.height * zoom) / 2f
        clipRect(bottom = frameHeight) {
            translate(left, top) {
                scale(zoom, pivot = Offset.Zero) {
                    val alpha = clarity.value
                    if (preview != null && alpha < 1f) drawImage(preview, dstSize = crop)
                    if (sharp != null && alpha > 0f) drawImage(sharp, dstSize = crop, alpha = alpha)
                }
            }
        }
    }
}
