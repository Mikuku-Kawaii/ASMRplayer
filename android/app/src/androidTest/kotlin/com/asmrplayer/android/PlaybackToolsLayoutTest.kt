package com.asmrplayer.android

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import com.asmrplayer.android.ui.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

@UnstableApi
class PlaybackToolsLayoutTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun floatingCaptionsLeadAlignedToolsAndSpeedOpensItsOwnSheet() {
        val state = PlayerScreenState(connected = true, index = 0, queue = listOf(QueueEntry("test", "雨夜")),
            session = PlaybackToolsState(ready = true, versionId = "test"), speed = 1.25f)
        ui.runOnUiThread {
            val model = ViewModelProvider(ui.activity)[PlayerViewModel::class.java]
            ui.activity.setContent {
                MaterialTheme(colorScheme = playerColors(true, "berry"), typography = PlayerTypography) {
                    FullPlayer(state, model, {}, {}, { _, _ -> })
                }
            }
        }
        ui.onNodeWithText("更多").performClick()
        ui.onNodeWithText("悬浮字幕").assertIsDisplayed().assertIsToggleable()
        ui.onNodeWithText("1.25×").assertIsDisplayed()
        val labels = listOf("悬浮字幕", "字幕与字号", "播放速度", "A–B 循环", "添加标记", "当前音轨标记", "下载管理")
        val rows = labels.map { ui.onNodeWithText(it, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot }
        rows.filter { it.height > 0 }.zipWithNext { a, b ->
            assertEquals(a.left, b.left, 1f)
            assertTrue(a.bottom <= b.top)
        }
        ui.onNodeWithText("下载管理").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("停止播放").assertDoesNotExist()
        if (InstrumentationRegistry.getArguments().getString("visualFixture") == "true") {
            val runner = InstrumentationRegistry.getInstrumentation()
            check(runner.targetContext.packageName.endsWith(".uitest"))
            // A modal sheet has its own window. Allow the platform to finish compositing it.
            runner.waitForIdleSync()
            runner.uiAutomation.waitForIdle(800, 5000)
            val sheet = runner.uiAutomation.takeScreenshot()
            File(ui.activity.getExternalFilesDir(null), "playback-tools.png").outputStream().use {
                sheet.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            sheet.recycle()
        }
        ui.onNodeWithText("播放速度").performScrollTo().performClick()
        ui.onNodeWithContentDescription("关闭播放速度").assertIsDisplayed()
        ui.onNodeWithText("悬浮字幕").assertDoesNotExist()
    }

    @Test fun largeTextKeepsCountsAndMarkerActionsSeparate() {
        var selected by mutableStateOf(false)
        var marked by mutableStateOf(false)
        var tool = ""
        ui.runOnUiThread { ui.activity.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.6f)) {
                MaterialTheme(colorScheme = playerColors(false, "berry"), typography = PlayerTypography) {
                    Surface {
                        Column(Modifier.width(320.dp).verticalScroll(rememberScrollState()).padding(16.dp)) {
                            PageTabs(selected, listOf(true to "作品集", false to "音轨歌单"),
                                counts = mapOf(true to 1, false to 1234)) { selected = it }
                            PlaybackToolList(1.25f, true, "129:05", marked, true, { marked = true }, { tool = it }, {})
                        }
                    }
                }
            }
        } }
        ui.onNodeWithText("音轨歌单").assertIsSelected()
        ui.onNodeWithText("1234").assertIsDisplayed()
        fun center(text: String) = ui.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center.y
        assertEquals(center("作品集"), center("音轨歌单"), 1f)
        assertEquals(center("1"), center("1234"), 1f)
        ui.onNodeWithText("作品集").performClick().assertIsSelected()
        ui.onNodeWithText("添加标记").performScrollTo().performClick()
        ui.onNodeWithText("已添加标记").assertIsDisplayed()
        ui.onNodeWithText("备注").performClick()
        ui.runOnIdle { assertEquals("edit-note", tool) }
    }
}
