package com.asmrplayer.android.ui

import android.os.Build
import androidx.compose.material3.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.sp
import com.asmrplayer.android.R

internal const val DEFAULT_APPEARANCE_MODE = "light"
internal const val DEFAULT_COLOR_PRESET = "wisteria"

/** The five swatches follow the Android roles, independently of the desktop preview. */
internal class AppPalette(
    val page: Color, val panel: Color, val raised: Color, val divider: Color,
    val ink: Color, val muted: Color, val outline: Color, val accent: Color,
    val onAccent: Color, val tonal: Color, val error: Color,
) {
    val swatches = listOf(page, tonal, accent, muted, ink)
    val alternate = accent.mixSrgb(ink, .34f) // --list-accent
}

// Match color-mix(in srgb, ...) in src/styles.css. Compose lerp interpolates in Oklab.
private fun Color.mixSrgb(other: Color, weight: Float) = Color(
    red = red + (other.red - red) * weight,
    green = green + (other.green - green) * weight,
    blue = blue + (other.blue - blue) * weight,
)

// The desktop reading area lifts the base and panel independently of the player chrome.
private fun desktopNight(
    base: Color, surface: Color, accent: Color, ink: Color, muted: Color,
    elevated: Color = surface.mixSrgb(ink, .06f), selection: Color? = null,
): AppPalette {
    val page = base.mixSrgb(ink, .07f)
    return AppPalette(
        page = page, panel = surface.mixSrgb(ink, .08f), raised = elevated.mixSrgb(ink, .08f),
        divider = page.mixSrgb(ink, .16f), outline = base.mixSrgb(muted, .85f),
        ink = ink, muted = muted, accent = accent, onAccent = base,
        tonal = selection ?: page.mixSrgb(accent, .16f), error = Color(0xFFF87171),
    )
}

// Ink Blue is the desktop light reference. The other hues use the same light surface hierarchy.
private fun daylight(
    page: Color, raised: Color, divider: Color, ink: Color, muted: Color, accent: Color, tonal: Color,
) = AppPalette(
    page = page, panel = Color.White, raised = raised, divider = divider,
    ink = ink, muted = muted, outline = page.mixSrgb(muted, .85f),
    accent = accent, onAccent = Color.White, tonal = tonal, error = Color(0xFFAA343C),
)

internal enum class ColorPreset(val key: String, val label: String, val night: AppPalette, val day: AppPalette) {
    InkBlue("ink_blue", "墨蓝",
        desktopNight(
            base = Color(0xFF171A21), surface = Color(0xFF1E222B), accent = Color(0xFFB4D5FD),
            ink = Color(0xFFDEE3EB), muted = Color(0xFFAAB3C2),
            elevated = Color(0xFF222934), selection = Color(0xFF2E3C4D),
        ),
        daylight(
            page = Color(0xFFF3F5F8), raised = Color(0xFFE8EDF4), divider = Color(0xFFCBD3DF),
            ink = Color(0xFF202936), muted = Color(0xFF526173),
            accent = Color(0xFF28558A), tonal = Color(0xFFDAE6F4),
        ),
    ),
    Wisteria(DEFAULT_COLOR_PRESET, "藤紫",
        desktopNight(
            base = Color(0xFF15131C), surface = Color(0xFF211E2A), accent = Color(0xFFB5A0FF),
            ink = Color(0xFFF0EDFF), muted = Color(0xFFBBB5D1),
        ),
        daylight(
            page = Color(0xFFF5F5F9), raised = Color(0xFFEDEDF5), divider = Color(0xFFD2D0DE),
            ink = Color(0xFF282737), muted = Color(0xFF605D70),
            accent = Color(0xFF6B55AC), tonal = Color(0xFFEAE6FB),
        ),
    ),
    Berry("berry", "莓粉",
        desktopNight(
            base = Color(0xFF171218), surface = Color(0xFF231C25), accent = Color(0xFFF18BB5),
            ink = Color(0xFFF7EDF4), muted = Color(0xFFCBB7C6),
        ),
        daylight(
            page = Color(0xFFF7F5F7), raised = Color(0xFFF1ECF0), divider = Color(0xFFDBCED6),
            ink = Color(0xFF302631), muted = Color(0xFF695C68),
            accent = Color(0xFFA34B72), tonal = Color(0xFFF8E5EF),
        ),
    ),
    Amber("amber", "琥珀烛光",
        desktopNight(
            base = Color(0xFF151210), surface = Color(0xFF211C18), accent = Color(0xFFE5B887),
            ink = Color(0xFFF5ECE3), muted = Color(0xFFB8ABA0),
        ),
        daylight(
            page = Color(0xFFF8F6F2), raised = Color(0xFFF3EDE6), divider = Color(0xFFDBD0C6),
            ink = Color(0xFF30281F), muted = Color(0xFF6A5F53),
            accent = Color(0xFF895C2B), tonal = Color(0xFFF6E9D8),
        ),
    );

    fun palette(dark: Boolean) = if (dark) night else day
    companion object { fun from(key: String) = entries.firstOrNull { it.key == key } ?: Wisteria }
}

internal fun playerColors(dark: Boolean, preset: String = DEFAULT_COLOR_PRESET): ColorScheme {
    val theme = ColorPreset.from(preset)
    val p = theme.palette(dark)
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val secondarySurface = lerp(p.panel, p.alternate, if (dark) .15f else .10f)
    return base.copy(
        primary = p.accent, onPrimary = p.onAccent, primaryContainer = p.tonal, onPrimaryContainer = p.ink,
        secondary = p.muted, onSecondary = p.page, secondaryContainer = p.tonal, onSecondaryContainer = p.ink,
        tertiary = p.alternate, onTertiary = p.page, tertiaryContainer = secondarySurface, onTertiaryContainer = p.ink,
        surfaceTint = p.accent, background = p.page, onBackground = p.ink,
        surface = if (dark) p.page else p.panel, onSurface = p.ink,
        surfaceVariant = if (dark) p.panel else p.raised, onSurfaceVariant = p.muted,
        surfaceContainerLowest = if (dark) lerp(p.page, Color.Black, .08f) else p.panel,
        surfaceContainerLow = p.panel, surfaceContainer = p.panel, surfaceContainerHigh = p.raised,
        surfaceContainerHighest = lerp(p.raised, p.ink, if (dark) .06f else .04f),
        surfaceDim = if (dark) p.page else p.raised, surfaceBright = if (dark) p.raised else p.panel,
        outline = p.outline, outlineVariant = p.divider, inversePrimary = theme.palette(!dark).accent,
        inverseSurface = p.ink, inverseOnSurface = p.page,
        error = p.error, onError = p.page, errorContainer = lerp(p.panel, p.error, .16f),
        onErrorContainer = p.ink, scrim = Color.Black,
    )
}

@OptIn(ExperimentalTextApi::class)
internal val PlayerFontFamily = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) FontFamily(
    listOf(400, 500, 600, 700).map { weight -> Font(R.font.noto_sans_sc,
        weight = FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight))) }
) else FontFamily.SansSerif

private fun type(size: Int, height: Int, weight: FontWeight = FontWeight.Medium) =
    TextStyle(fontFamily = PlayerFontFamily, fontSize = size.sp, lineHeight = height.sp, fontWeight = weight,
        letterSpacing = 0.sp, fontFeatureSettings = "tnum",
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))

internal val PlayerTypography = Typography(
    displayLarge = type(36, 44, FontWeight.SemiBold), displayMedium = type(30, 38, FontWeight.SemiBold),
    displaySmall = type(26, 34, FontWeight.SemiBold), headlineLarge = type(24, 32, FontWeight.SemiBold),
    headlineMedium = type(22, 30, FontWeight.SemiBold), headlineSmall = type(20, 28, FontWeight.SemiBold),
    titleLarge = type(18, 26, FontWeight.SemiBold), titleMedium = type(15, 22, FontWeight.SemiBold),
    titleSmall = type(14, 20, FontWeight.SemiBold), bodyLarge = type(15, 23), bodyMedium = type(13, 20),
    bodySmall = type(12, 18), labelLarge = type(13, 18),
    labelMedium = type(12, 16), labelSmall = type(11, 15),
)
