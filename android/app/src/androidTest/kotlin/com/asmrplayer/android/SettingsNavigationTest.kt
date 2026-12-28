package com.asmrplayer.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.subtitles.FloatingSubtitleSettings
import com.asmrplayer.android.ui.ColorPreset
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@UnstableApi
class SettingsNavigationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun openSettings(): PlayerViewModel {
        val model = ui.runOnUiThread {
            check(ui.activity.packageName.endsWith(".uitest"))
            ViewModelProvider(ui.activity)[PlayerViewModel::class.java]
        }
        ui.onNodeWithContentDescription("设置").performClick()
        return model
    }

    @Test fun allGroupsNavigateAndReturn() {
        openSettings()
        val titles = listOf("播放偏好", "外观", "字幕与台本", "音效与均衡器", "耳机与设备", "内容显示",
            "系统媒体与灵动岛", "作品目录与扫描", "在线来源", "任务中心", "存储与缓存", "跨设备同步", "备份与恢复", "应用更新")
        for (title in titles) {
            ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(title))
            ui.onNode(hasText(title) and hasClickAction()).performClick()
            val heading = if (title == "跨设备同步") hasText(title) or hasText("连接 WebDAV") else hasText(title)
            ui.onAllNodes(heading).onFirst().assertIsDisplayed()
            ui.onNodeWithContentDescription("返回").performClick()
            ui.onNodeWithContentDescription("搜索设置").assertIsDisplayed()
        }
    }

    @Test fun floatingSearchAndIndependentSizesPersistWithoutEnablingOverlay() {
        val model = openSettings()
        val prefs = model.floatingSubtitles
        val previous = prefs.options.value
        val script = prefs.scriptSize
        val enabled = prefs.enabled.value
        try {
            ui.runOnUiThread {
                prefs.scriptSize = 20f
                prefs.update(previous.copy(always = false, keepPaused = false, background = true, sizeSp = 24))
            }
            ui.onNodeWithContentDescription("搜索设置").performClick()
            ui.onNode(hasSetTextAction()).performTextInput("悬浮 底色")
            ui.onNodeWithText("悬浮字幕").performClick()
            ui.onNodeWithText("一直显示").performScrollTo().performClick().assertIsSelected()
            ui.onNodeWithContentDescription("增大悬浮字号").performScrollTo().performClick()
            ui.onNodeWithText("显示底色").performScrollTo().performClick().assertIsOff()
            ui.onNodeWithText("暂停时保留").performScrollTo().performClick().assertIsOn()
            val saved = FloatingSubtitleSettings(ui.activity.applicationContext)
            assertEquals(previous.copy(always = true, keepPaused = true, background = false, sizeSp = 25), saved.options.value)
            assertEquals(20f, saved.scriptSize)
            assertEquals(enabled, prefs.enabled.value)
            ui.onNodeWithContentDescription("返回").performClick()
            ui.onNodeWithText("悬浮 底色").assertExists()
            ui.onNodeWithContentDescription("返回").performClick()
            ui.onNodeWithText("字幕与台本").performClick()
            ui.onNodeWithText("台本字号").performClick()
            ui.onNodeWithContentDescription("增大台本字号").performClick()
            ui.onNodeWithText("完成").performClick()
            assertEquals(22f, prefs.scriptSize)
            assertEquals(25, prefs.options.value.sizeSp)
        } finally {
            ui.runOnUiThread { prefs.update(previous); prefs.scriptSize = script }
        }
    }

    @Test fun paletteAndModeChoicesKeepIndependentState() {
        val model = openSettings()
        val original = model.screenState.value
        try {
            ui.onNodeWithText("外观").performClick()
            for ((label, key) in listOf("深色" to "dark", "浅色" to "light", "跟随系统" to "system")) {
                ui.onNodeWithText(label).performScrollTo().performClick().assertIsSelected()
                for (preset in ColorPreset.entries) {
                    ui.onNodeWithText(preset.label).performScrollTo().performClick().assertIsSelected()
                    assertEquals(preset.key, model.screenState.value.colorPreset)
                    assertEquals(key, model.screenState.value.theme)
                }
            }
        } finally {
            ui.runOnUiThread {
                model.setTheme(original.theme)
                model.setColorPreset(original.colorPreset)
            }
        }
    }
}
