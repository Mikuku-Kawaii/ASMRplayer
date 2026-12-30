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

    @Test fun automaticProcessingCoversAllConflictsEvenWhenManualRowsAreOffscreen() {
        check(ui.activity.packageName.endsWith(".uitest"))
        val choices = listOf(
            JSONObject().put("device", "pc").put("seq", 1).put("value", true),
            JSONObject().put("device", "phone").put("seq", 2).put("value", false),
        )
        val conflicts = List(1294) { SyncConflict("work|$it|", choices, "作品 $it") }
        var info by mutableStateOf(SyncStatus(Storage.WEBDAV, true, true, 1294, 0, conflicts, 1L,
            AutoSyncPolicy(true, true), "", 0, ""))
        val decisions = mutableListOf<Pair<ConflictMode,Boolean>>()
        var singles = 0
        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = playerColors(true), typography = PlayerTypography) {
                    ConnectedSync(info, true, "", {}, {}, {}, {},
                        resolve = { _, _, _ -> singles++ },
                        resetChoice = { info = info.copy(conflictMode = ConflictMode.ASK) },
                        resume = {})
                    SyncConflictPrompt(info, true) { mode, remember ->
                        decisions.add(mode to remember)
                        info = info.copy(conflictPrompt = null, conflictMode = if (remember) mode else ConflictMode.ASK,
                            conflicts = if (mode == ConflictMode.AUTOMATIC) emptyList() else conflicts)
                    }
                }
            }
        }
        ui.onNodeWithText("一键合并").assertDoesNotExist()
        ui.onNodeWithText("记住我的选择").assertDoesNotExist()
        ui.runOnIdle { info = info.copy(conflictPrompt = "first") }
        ui.onNodeWithText("有 1,294 项修改需要选择").assertIsDisplayed()
        ui.onNodeWithText("记住我的选择").assertIsOn().performClick().assertIsOff()
        ui.onNodeWithText("手动处理").performClick()
        ui.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("作品 0"))
        ui.onNodeWithText("作品 0").assertIsDisplayed()
        ui.onNodeWithText("作品 1293").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf(ConflictMode.MANUAL to false), decisions)
            info = info.copy(conflictPrompt = "next")
        }
        ui.onNodeWithText("记住我的选择").assertIsOn()
        ui.onNodeWithText("自动处理").performClick()
        ui.runOnIdle { assertEquals(ConflictMode.AUTOMATIC to true, decisions.last()); assertEquals(0, singles) }
        ui.onNodeWithText("记住我的选择").assertDoesNotExist()
        ui.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("恢复询问"))
        ui.onNodeWithText("恢复询问").performClick()
        ui.runOnIdle { assertEquals(ConflictMode.ASK, info.conflictMode) }
    }

    @Test fun supabaseHasSeparatePlaybackAndCloudIntervals() {
        check(ui.activity.packageName.endsWith(".uitest"))
        var info by mutableStateOf(SyncStatus(Storage.SUPABASE, true, true, 0, 0, emptyList(), 0L,
            AutoSyncPolicy(periodic=true), "", 0, ""))
        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = playerColors(true), typography = PlayerTypography) {
                    ConnectedSync(info, true, "", {}, {}, { info = info.copy(autoPolicy=it) }, {}, { _, _, _ -> }, {}, {})
                }
            }
        }
        ui.onNodeWithText("播放同步间隔").performScrollTo().performClick()
        ui.onNodeWithText("10 分钟").performClick()
        ui.onNodeWithText("云端检查间隔").performScrollTo().performClick()
        ui.onNodeWithText("15 秒").performClick()
        ui.runOnIdle {
            assertEquals(AutoSyncPolicy(periodic=true,positionIntervalMinutes=10,peerIntervalSeconds=15),info.autoPolicy)
        }
        ui.onNodeWithText("后台自动同步").performScrollTo().performClick()
        ui.onNodeWithText("云端检查间隔").assertDoesNotExist()
        ui.onNodeWithText("播放同步间隔").assertDoesNotExist()
    }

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
                                { updated = updated.copy(autoPolicy = it) }, { logout = true }, { _, _, _ -> }, {}, {})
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
        ui.onNodeWithText("播放同步间隔").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("云端检查间隔").assertDoesNotExist()
        ui.onNodeWithText("空闲同步间隔").performScrollTo().performClick()
        ui.onNodeWithText("60 分钟").performClick()
        ui.waitUntil(5000) { ui.onAllNodes(isPopup()).fetchSemanticsNodes().isEmpty() }
        assertEquals(60, updated.autoPolicy.intervalMinutes)
        // This is a separate lazy item below the expanded automatic-sync section.
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("退出此设备"))
        ui.onNodeWithText("退出此设备").assertIsDisplayed().performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("取消").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("取消").performClick()
        assertFalse(logout)
        ui.onNodeWithText("退出此设备").performClick()
        ui.onNodeWithText("退出").performClick()
        assertTrue(logout)
    }
}
