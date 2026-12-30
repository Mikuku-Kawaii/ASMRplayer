package com.asmrplayer.android.ui

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

internal val LocalUiMotion = compositionLocalOf { true }

/** Overlay only slow requests. Adding a row here would shift the content during navigation. */
@Composable
internal fun RouteLoadingIndicator() {
    val visible by produceState(false) { kotlinx.coroutines.delay(250); value = true }
    if (visible) {
        Box(Modifier.fillMaxWidth().statusBarsPadding().padding(top = 56.dp), contentAlignment = Alignment.TopCenter) {
            LoadingRing(modifier = Modifier.size(40.dp).background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape))
        }
    }
}

/** Also reacts when the system animation setting changes while this screen is open. */
@Composable
internal fun rememberUiMotion(lowEffects: Boolean): Boolean {
    val resolver = LocalContext.current.contentResolver
    fun systemEnabled() = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    var system by remember(resolver) { mutableStateOf(systemEnabled()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { system = systemEnabled() }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        system = systemEnabled()
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return !lowEffects && system
}

@Composable
internal fun MotionReveal(visible: Boolean, content: @Composable () -> Unit) {
    if (!LocalUiMotion.current) { if (visible) content() }
    else AnimatedVisibility(visible,
        enter = expandVertically(tween(240, easing = MotionEase), expandFrom = androidx.compose.ui.Alignment.Top) + fadeIn(tween(180)),
        exit = shrinkVertically(tween(240, easing = MotionEase), shrinkTowards = androidx.compose.ui.Alignment.Top) + fadeOut(tween(180))) { content() }
}

@Composable
internal fun motionColor(target: Color): Color = animateColorAsState(target,
    if (LocalUiMotion.current) tween(180) else snap(), label = "state color").value

/** Animate the semantic palette together, including contrast pairs, when choosing a preset. */
@Composable
internal fun motionColors(target: ColorScheme, enabled: Boolean): ColorScheme {
    // Keep the same scheme instance when playback, navigation or library state changes.
    var displayed by remember { mutableStateOf(target) }
    LaunchedEffect(target, enabled) {
        if (enabled && displayed !== target) {
            val from = displayed
            animate(0f, 1f, animationSpec = tween(220)) { fraction, _ ->
                displayed = if (fraction >= 1f) target else blendScheme(from, target, fraction)
            }
        } else displayed = target
    }
    return if (enabled) displayed else target
}

private fun blendScheme(from: ColorScheme, target: ColorScheme, fraction: Float): ColorScheme {
    fun color(a: Color, b: Color) = if (a == b) a else androidx.compose.ui.graphics.lerp(a, b, fraction)
    return target.copy(
        primary = color(from.primary, target.primary), onPrimary = color(from.onPrimary, target.onPrimary),
        primaryContainer = color(from.primaryContainer, target.primaryContainer), onPrimaryContainer = color(from.onPrimaryContainer, target.onPrimaryContainer),
        inversePrimary = color(from.inversePrimary, target.inversePrimary), secondary = color(from.secondary, target.secondary),
        onSecondary = color(from.onSecondary, target.onSecondary), secondaryContainer = color(from.secondaryContainer, target.secondaryContainer),
        onSecondaryContainer = color(from.onSecondaryContainer, target.onSecondaryContainer), tertiary = color(from.tertiary, target.tertiary),
        onTertiary = color(from.onTertiary, target.onTertiary), tertiaryContainer = color(from.tertiaryContainer, target.tertiaryContainer),
        onTertiaryContainer = color(from.onTertiaryContainer, target.onTertiaryContainer), background = color(from.background, target.background),
        onBackground = color(from.onBackground, target.onBackground), surface = color(from.surface, target.surface), onSurface = color(from.onSurface, target.onSurface),
        surfaceVariant = color(from.surfaceVariant, target.surfaceVariant), onSurfaceVariant = color(from.onSurfaceVariant, target.onSurfaceVariant),
        surfaceTint = color(from.surfaceTint, target.surfaceTint), inverseSurface = color(from.inverseSurface, target.inverseSurface),
        inverseOnSurface = color(from.inverseOnSurface, target.inverseOnSurface), error = color(from.error, target.error), onError = color(from.onError, target.onError),
        errorContainer = color(from.errorContainer, target.errorContainer), onErrorContainer = color(from.onErrorContainer, target.onErrorContainer),
        outline = color(from.outline, target.outline), outlineVariant = color(from.outlineVariant, target.outlineVariant), scrim = color(from.scrim, target.scrim),
        surfaceBright = color(from.surfaceBright, target.surfaceBright), surfaceDim = color(from.surfaceDim, target.surfaceDim),
        surfaceContainer = color(from.surfaceContainer, target.surfaceContainer), surfaceContainerLow = color(from.surfaceContainerLow, target.surfaceContainerLow),
        surfaceContainerLowest = color(from.surfaceContainerLowest, target.surfaceContainerLowest), surfaceContainerHigh = color(from.surfaceContainerHigh, target.surfaceContainerHigh),
        surfaceContainerHighest = color(from.surfaceContainerHighest, target.surfaceContainerHighest))
}

@Composable
internal fun Modifier.sizeMotion(): Modifier = if (LocalUiMotion.current)
    animateContentSize(tween(240, easing = MotionEase)) else this

/** Ripple stays native. Only compact buttons compress, never full-width actions or cards. */
@Composable
internal fun Modifier.pressMotion(source: MutableInteractionSource, pressedScale: Float = .98f): Modifier {
    val pressed by source.collectIsPressedAsState()
    val enabled = LocalUiMotion.current
    val limit = with(LocalDensity.current) { 200.dp.toPx() }
    var compact by remember { mutableStateOf(true) }
    val scale by animateFloatAsState(if (pressed && enabled && compact) pressedScale else 1f,
        if (enabled) tween(if (pressed) 70 else 110, easing = LinearOutSlowInEasing) else snap(), label = "button pressure")
    return onSizeChanged { compact = it.width <= limit }
        .graphicsLayer { scaleX = scale; scaleY = scale }
}

@Composable
internal fun MotionButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit) {
    val source = remember { MutableInteractionSource() }
    Button(onClick, modifier.pressMotion(source), enabled, interactionSource = source, content = content)
}

@Composable
internal fun MotionTextButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit) {
    val source = remember { MutableInteractionSource() }
    TextButton(onClick, modifier.pressMotion(source), enabled, interactionSource = source, content = content)
}

@Composable
internal fun MotionOutlinedButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit) {
    val source = remember { MutableInteractionSource() }
    OutlinedButton(onClick, modifier.pressMotion(source), enabled, interactionSource = source, content = content)
}

@Composable
internal fun MotionIconButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable () -> Unit) {
    val source = remember { MutableInteractionSource() }
    IconButton(onClick, modifier.pressMotion(source,.97f), enabled, interactionSource = source, content = content)
}

@Composable
internal fun MotionFilledIconButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable () -> Unit) {
    val source = remember { MutableInteractionSource() }
    FilledIconButton(onClick, modifier.pressMotion(source,.97f), enabled, interactionSource = source, content = content)
}

@Composable
internal fun MotionIconToggleButton(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, content: @Composable () -> Unit) {
    val source = remember { MutableInteractionSource() }
    IconToggleButton(checked, onCheckedChange, modifier.pressMotion(source,.97f), enabled, interactionSource = source, content = content)
}
