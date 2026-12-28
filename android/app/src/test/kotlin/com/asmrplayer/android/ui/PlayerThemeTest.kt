package com.asmrplayer.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerThemeTest {
    @Test fun paletteSwatchesKeepAndroidRolesInBothModes() {
        for (preset in ColorPreset.entries) for (dark in listOf(false, true)) {
            val colors = playerColors(dark, preset.key)
            assertEquals(preset.palette(dark).swatches, listOf(
                colors.background, colors.primaryContainer, colors.primary,
                colors.onSurfaceVariant, colors.onSurface,
            ))
            assertEquals(colors.primaryContainer, colors.secondaryContainer)
            assertEquals(colors.primary, colors.surfaceTint)
            assertEquals(preset.palette(!dark).accent, colors.inversePrimary)
        }
    }

    @Test fun desktopColorsMatchTheReadingAreaAfterSrgbBlending() {
        // Order follows the phone preview. The page includes the desktop reading area's 7% lift.
        fun check(palette: AppPalette, vararg rgb: Int) {
            assertEquals(rgb.map { Color(it or 0xFF000000.toInt()) }, palette.swatches)
        }
        check(ColorPreset.InkBlue.night, 0x25282F, 0x2E3C4D, 0xB4D5FD, 0xAAB3C2, 0xDEE3EB)
        check(ColorPreset.Wisteria.night, 0x24222C, 0x3B364E, 0xB5A0FF, 0xBBB5D1, 0xF0EDFF)
        check(ColorPreset.Berry.night, 0x272127, 0x47323E, 0xF18BB5, 0xCBB7C6, 0xF7EDF4)
        check(ColorPreset.Amber.night, 0x25211F, 0x443930, 0xE5B887, 0xB8ABA0, 0xF5ECE3)
        check(ColorPreset.InkBlue.day, 0xF3F5F8, 0xDAE6F4, 0x28558A, 0x526173, 0x202936)
    }

    @Test fun actionsAndTrackTextRemainLegibleOnNormalAndSelectedRows() {
        for (preset in ColorPreset.entries) for (dark in listOf(false, true)) {
            val p = preset.palette(dark)
            fun check(text: Color, background: Color) {
                val a = text.luminance()
                val b = background.luminance()
                val ratio = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
                assertTrue("$preset dark=$dark, $text on $background, contrast $ratio", ratio >= 4.5f)
            }
            check(p.onAccent, p.accent)
            for (surface in listOf(p.page, p.panel, p.tonal)) {
                check(p.ink, surface)
                check(p.muted, surface)
                check(p.accent, surface)
            }
        }
    }
}
