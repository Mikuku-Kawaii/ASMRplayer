package com.asmrplayer.android

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.ui.SubtitleSettingsPage
import org.junit.Rule
import org.junit.Test

@UnstableApi
class SubtitlePackSettingsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun automaticFetchCanBeChangedWithoutPlayback() {
        lateinit var model: PlayerViewModel
        ui.runOnUiThread {
            check(ui.activity.packageName.endsWith(".uitest"))
            model = ViewModelProvider(ui.activity)[PlayerViewModel::class.java]
            model.tools.enableOnlinePacks(false)
            ui.activity.setContent {
                MaterialTheme { Surface { SubtitleSettingsPage(PlayerScreenState(), LibraryToolsState(), model.tools,
                    floating = model.floatingSubtitles) { _, _ -> } } }
            }
        }
        try {
            val toggle = ui.onNodeWithText("自动抓取字幕")
            toggle.assertIsDisplayed().assertIsOff().performClick().assertIsOn()
            toggle.performClick().assertIsOff()
        } finally {
            ui.runOnUiThread { model.tools.enableOnlinePacks(false) }
        }
    }

    @Test fun manualFetchAndImportRemainAvailableWhenAutomaticLookupIsDisabled() {
        lateinit var tools: LibraryTools
        ui.runOnUiThread {
            check(ui.activity.packageName.endsWith(".uitest"))
            tools = ViewModelProvider(ui.activity)[PlayerViewModel::class.java].tools
            tools.enableOnlinePacks(false)
            ui.activity.setContent {
                MaterialTheme {
                    Surface {
                        SubtitleSettingsPage(PlayerScreenState(), LibraryToolsState(versionId = "synthetic"),
                            tools, inlineChoices = true) { _, _ -> }
                    }
                }
            }
        }
        ui.onNodeWithText("自动抓取字幕").assertDoesNotExist()
        ui.onNodeWithText("来春屋在线字幕补充").assertDoesNotExist()
        ui.onNodeWithText("多来源抓取").assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithText("导入 ZIP 字幕包").assertIsDisplayed().assertIsEnabled()
    }
}
