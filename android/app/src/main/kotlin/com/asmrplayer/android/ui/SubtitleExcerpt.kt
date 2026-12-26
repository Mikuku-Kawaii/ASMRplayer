package com.asmrplayer.android.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.asmrplayer.android.subtitles.BilingualSubtitles
import com.asmrplayer.android.subtitles.largestFittingSize

@Composable
internal fun SubtitleExcerpt(subtitles: BilingualSubtitles, position: Long) {
    val original = subtitles.original?.takeIf { it.cues.isNotEmpty() }
    val translation = subtitles.translation?.takeIf { it.cues.isNotEmpty() }
    val offset = subtitles.preference.offsetMs
    val translatedOffset = offset + subtitles.preference.translationOffsetMs
    val track = original ?: translation
    val primaryOffset = if (original == null) translatedOffset else offset
    val active = track?.active(position, primaryOffset).orEmpty()
    val primary = active.ifEmpty { track?.display(position, primaryOffset).orEmpty() }.joinToString("\n") { it.text }
    val secondary = if (original != null && translation != null) {
        translation.active(position, translatedOffset).joinToString("\n") { it.text }
    } else null
    val colors = MaterialTheme.colorScheme
    val primaryInk = if (active.isNotEmpty()) colors.onSurface else colors.onSurfaceVariant.copy(alpha = .72f)
    val originalStyle = MaterialTheme.typography.bodyLarge
    val translatedStyle = MaterialTheme.typography.bodyMedium
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 2.dp
        val gapHeight = with(LocalDensity.current) { gap.roundToPx() }
        // Let the excerpt grow into the artwork before reducing the font. Fit
        // both languages together so the original cannot push out the translation.
        val scale = remember(primary, secondary, constraints, originalStyle, translatedStyle, measurer, gapHeight) {
            val width = Constraints(maxWidth = constraints.maxWidth)
            fun height(value: String, style: TextStyle): Int = maxOf(
                measurer.measure(value, style, constraints = width).size.height,
                measurer.measure("\n", style, constraints = width).size.height
            )
            largestFittingSize(100, minimum = 65) { percent ->
                val factor = percent / 100f
                val first = height(primary, originalStyle.scaled(factor))
                val second = if (secondary == null) 0 else gapHeight + height(secondary, translatedStyle.scaled(factor))
                first + second <= constraints.maxHeight
            } / 100f
        }
        // Very large paragraphs can still be read without shrinking to a few pixels.
        val scroll = rememberScrollState()
        LaunchedEffect(primary, secondary) { scroll.scrollTo(0) }
        Column(Modifier.fillMaxWidth().verticalScroll(scroll), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(gap)) {
            ExcerptLine(primary, originalStyle.scaled(scale), primaryInk,
                if (secondary != null) Alignment.BottomCenter else Alignment.Center)
            if (secondary != null) {
                ExcerptLine(secondary, translatedStyle.scaled(scale), colors.onSurfaceVariant.copy(alpha = .90f), Alignment.TopCenter)
            }
        }
    }
}

private fun TextStyle.scaled(factor: Float) = copy(fontSize = fontSize * factor, lineHeight = lineHeight * factor)

@Composable
private fun ExcerptLine(value: String, style: TextStyle, ink: Color, alignment: Alignment) {
    val line: @Composable (String) -> Unit = { text ->
        Text(text, Modifier.fillMaxWidth(), style = style, textAlign = TextAlign.Center, color = ink)
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = alignment) {
        // Reserve two actual font lines, keeping short originals and translations close together.
        Text("", Modifier.clearAndSetSemantics {}, minLines = 2, style = style)
        if (LocalUiMotion.current) {
            val lift = with(LocalDensity.current) { 4.dp.roundToPx() }
            AnimatedContent(value, contentAlignment = alignment, transitionSpec = {
                ((fadeIn(tween(180)) + slideInVertically(tween(180)) { lift }) togetherWith fadeOut(tween(90))).using(null)
            }, label = "字幕换句") { line(it) }
        } else line(value)
    }
}
