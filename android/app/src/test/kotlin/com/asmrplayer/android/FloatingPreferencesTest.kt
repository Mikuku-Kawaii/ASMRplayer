package com.asmrplayer.android

import com.asmrplayer.android.subtitles.FloatingPreferences
import org.junit.Assert.*
import org.junit.Test

class FloatingPreferencesTest {
    @Test fun defaultIsBackgroundPlaybackOnly() {
        val defaults = FloatingPreferences()
        assertTrue(defaults.background)
        assertTrue(defaults.visible(true, false, true, playing = true, paused = false))
        assertFalse(defaults.visible(true, true, true, playing = true, paused = false))
        assertFalse(defaults.visible(true, false, true, playing = false, paused = true))
    }

    @Test fun pauseRetentionRespectsVisibilityAndNeverShowsStoppedMedia() {
        val paused = FloatingPreferences(keepPaused = true)
        assertTrue(paused.visible(true, false, true, playing = false, paused = true))
        assertFalse(paused.visible(true, true, true, playing = false, paused = true))
        val always = paused.copy(always = true)
        for (foreground in listOf(true, false)) {
            assertTrue(always.visible(true, foreground, true, playing = false, paused = true))
            assertTrue(always.visible(true, foreground, true, playing = true, paused = false))
            assertFalse(always.visible(true, foreground, true, playing = false, paused = false))
            assertFalse(always.visible(false, foreground, true, playing = true, paused = false))
            assertFalse(always.visible(true, foreground, false, playing = true, paused = false))
            assertFalse(always.visible(true, foreground, false, playing = false, paused = true))
        }
    }
}
