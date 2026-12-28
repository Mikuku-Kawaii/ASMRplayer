package com.asmrplayer.android.sync

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.asmrplayer.android.MainActivity
import com.asmrplayer.android.ui.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SyncDashboardTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun connectedSummaryAndActionsWorkWithoutARealCloudAccount() {
        check(ui.activity.packageName.endsWith(".uitest"))
        val sample = SyncStatus(Storage.WEBDAV, true, true, 1286, 0, emptyList(), System.currentTimeMillis(),
            AutoSyncPolicy(true, true), "", 0, "",
            details = JSONObject().put("summary", JSONArray().put(JSONObject().put("label", "测试记录").put("total", 1286))),
            accountLabel = maskedAccount("listen@example.com"))
        var updated by mutableStateOf(sample)
        var requests = 0
        var logout = false
        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = playerColors(true), typography = PlayerTypography) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column(Modifier.statusBarsPadding()) {
                            RouteHeader("跨设备同步", {}, settings = true)
                            ConnectedSync(updated, true, "", {}, { requests++ },
                                { updated = updated.copy(autoPolicy = it) }, { logout = true }, { _, _, _ -> }, {})
                        }
                    }
                }
            }
        }
        ui.onNodeWithText("已同步 1,286 条记录").assertIsDisplayed()
        ui.onNodeWithText("l•••@example.com").assertIsDisplayed()
        ui.onNodeWithText("listen@example.com").assertDoesNotExist()
        ui.onNodeWithText("测试记录").assertDoesNotExist()
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("captureSettings") == "true") {
            ui.waitForIdle()
            val snapshot = ui.onRoot().captureToImage().asAndroidBitmap()
            ui.activity.openFileOutput("sync-preview.png", 0).use { file ->
                snapshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, file)
            }
        }
        ui.onNodeWithText("立即同步").performClick()
        assertEquals(1, requests)
        ui.onNodeWithContentDescription("同步结果").performClick()
        ui.onNodeWithText("测试记录").assertIsDisplayed()
        ui.onNodeWithText("关闭").performClick()
        ui.onNodeWithText("后台自动同步").performScrollTo().assertIsOn().performClick()
        ui.onNodeWithText("空闲同步间隔").assertDoesNotExist()
        ui.onNodeWithText("后台自动同步").performClick()
        ui.onNodeWithText("空闲同步间隔").performScrollTo().performClick()
        ui.onNodeWithText("60 分钟").performClick()
        assertEquals(60, updated.autoPolicy.intervalMinutes)
        ui.onNodeWithText("退出此设备").performScrollTo().performClick()
        ui.onNodeWithText("取消").performClick()
        assertFalse(logout)
        ui.onNodeWithText("退出此设备").performClick()
        ui.onNodeWithText("退出").performClick()
        assertTrue(logout)
    }
}
