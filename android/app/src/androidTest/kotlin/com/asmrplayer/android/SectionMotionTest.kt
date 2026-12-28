package com.asmrplayer.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.asmrplayer.android.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class SectionMotionTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun x(tag: String) = ui.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.x

    @Test fun switchingSectionsMovesOnlyTheBodyAndHidesOutgoingActionsEvenOnReversal() {
        var section by mutableIntStateOf(0)
        ui.runOnUiThread { ui.activity.setContent {
            Column {
                Box(Modifier.size(48.dp).testTag("header"))
                SectionMotion(section, Modifier.fillMaxWidth(), order = { it }) { page ->
                    Box(Modifier.size(72.dp).testTag("page-$page"))
                }
            }
        } }
        val origin = x("page-0")
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { section = 1 }
            ui.mainClock.advanceTimeBy(64)
            assertTrue(x("page-1") > origin + 1)
            assertEquals(origin, x("header"), .5f)
            ui.onNodeWithTag("page-0").assertDoesNotExist()
            ui.runOnUiThread { section = 0 }
            ui.mainClock.advanceTimeBy(48)
            ui.onNodeWithTag("page-1").assertDoesNotExist()
            ui.onNodeWithTag("page-0").assertIsDisplayed()
            ui.mainClock.advanceTimeBy(360)
            assertEquals(origin, x("page-0"), .5f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    @Test fun listMotionTracksSelectionOnlyAndRespectsReducedEffects() {
        var tab by mutableIntStateOf(0)
        var revision by mutableIntStateOf(0)
        var motion by mutableStateOf(true)
        ui.runOnUiThread { ui.activity.setContent {
            CompositionLocalProvider(LocalUiMotion provides motion) {
                val entrance = Modifier.sectionEntrance(tab, tab)
                Column {
                    key(revision) { Box(Modifier.size(48.dp).then(entrance).testTag("row")) }
                    SectionMotion(tab, order = { it }) { page ->
                        Box(Modifier.size(48.dp).testTag("tab-$page"))
                    }
                }
            }
        } }
        val origin = x("row")
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { tab = 1 }
            ui.mainClock.advanceTimeBy(64)
            assertTrue(x("row") > origin + 1)
            ui.mainClock.advanceTimeBy(320)
            ui.runOnUiThread { revision++ }
            ui.mainClock.advanceTimeBy(48)
            assertEquals(origin, x("row"), .5f)
            ui.runOnUiThread { motion = false; tab = 0 }
            ui.mainClock.advanceTimeBy(48)
            assertEquals(origin, x("row"), .5f)
            assertEquals(origin, x("tab-0"), .5f)
            ui.onNodeWithTag("tab-1").assertDoesNotExist()
        } finally { ui.mainClock.autoAdvance = true }
    }

    @Test fun playerToolsShareOneSheetWhileContentAndHeightChange() {
        var tool by mutableStateOf("tools")
        var open by mutableStateOf(true)
        ui.runOnUiThread { ui.activity.setContent {
            if (open) PlayerSheetPages(tool, title = { it }, close = { open = false },
                contentScrolls = { it == "timeline" }) { page ->
                Box(Modifier.fillMaxWidth().height(if (page == "tools") 280.dp else 96.dp).testTag(page))
            }
        } }
        val top = ui.onNodeWithTag("tools").fetchSemanticsNode().positionInRoot.y
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { tool = "timeline" }
            ui.mainClock.advanceTimeBy(80)
            ui.onNodeWithContentDescription("关闭tools").assertDoesNotExist()
            val midway = ui.onNodeWithTag("timeline").fetchSemanticsNode().positionInRoot.y
            ui.mainClock.advanceTimeBy(400)
            val end = ui.onNodeWithTag("timeline").fetchSemanticsNode().positionInRoot.y
            assertTrue("Sheet jumped or reopened: $top, $midway, $end", midway > top && midway < end)
        } finally { ui.mainClock.autoAdvance = true }
        ui.onNodeWithContentDescription("关闭timeline").performClick()
        ui.waitUntil(5000) { !open }
    }

    @Test fun fullPlayerLiftsFromTheBottomAndReturnsToTheOriginalRoute() {
        var route by mutableStateOf(MotionDestination(null, 0))
        ui.runOnUiThread { ui.activity.setContent {
            RouteMotionHost(route) { dest -> Box(Modifier.fillMaxSize().testTag(dest.route ?: "home")) }
        } }
        val origin = ui.onNodeWithTag("home").fetchSemanticsNode().positionInRoot
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { route = MotionDestination("player", 1) }
            ui.mainClock.advanceTimeBy(64)
            val entering = ui.onNodeWithTag("player").fetchSemanticsNode().positionInRoot
            assertEquals(origin.x, entering.x, .5f)
            assertTrue(entering.y > origin.y + 1f)
            ui.runOnUiThread { route = MotionDestination(null, 0) }
            ui.mainClock.advanceTimeBy(400)
            ui.onNodeWithTag("player").assertDoesNotExist()
            assertEquals(origin, ui.onNodeWithTag("home").fetchSemanticsNode().positionInRoot)
        } finally { ui.mainClock.autoAdvance = true }
    }
}
