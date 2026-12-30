package com.asmrplayer.android

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.asmrplayer.android.sync.ResetPlan
import com.asmrplayer.android.sync.Storage
import com.asmrplayer.android.ui.ManageSpacePage
import com.asmrplayer.android.ui.PlayerTypography
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ManageSpaceTest {
    @get:Rule val ui = createAndroidComposeRule<ManageSpaceActivity>()

    @Test fun systemAndInAppEntryShareAConfirmOnlyFlow() {
        assertEquals(ManageSpaceActivity::class.java.name, ui.activity.applicationInfo.manageSpaceActivityName)
        val plan = ResetPlan("783f3c16-62be-420d-bcc4-41297873fb20",
            mapOf(Storage.WEBDAV to "a•••", Storage.SUPABASE to "b•••"), 1)
        var state by mutableStateOf(ManageSpaceState(loading = false, plan = plan))
        val submissions = mutableListOf<Set<Storage>>()
        ui.runOnUiThread { ui.activity.setContent {
            MaterialTheme(typography = PlayerTypography) {
                ManageSpacePage(state, { id, checked ->
                    state = state.copy(selected = if (checked) state.selected + id else state.selected - id)
                }, {
                    submissions += state.selected
                    state = state.copy(progress = "正在处理…")
                }, {})
            }
        } }
        ui.onNodeWithText("WebDAV").assertIsOff()
        ui.onNodeWithText("Supabase").assertIsOff()
        ui.onNodeWithText("仅清除本机数据").performScrollTo().performClick()
        ui.onNodeWithText("本次不会删除云端同步文件", substring = true).assertExists()
        ui.onNode(hasText("取消") and hasAnyAncestor(isDialog())).performClick()
        ui.onNodeWithText("WebDAV").performScrollTo().performClick().assertIsOn()
        ui.onNodeWithText("清除并删除副本").performScrollTo().performClick()
        ui.onNodeWithText("还将删除 WebDAV", substring = true).assertExists()
        assertTrue(submissions.isEmpty())
        ui.onNodeWithText("确认清除").performClick()
        ui.onNodeWithText("清除并删除副本").assertIsNotEnabled()
        ui.onNodeWithContentDescription("加载中").assertIsDisplayed()
        ui.onNodeWithText("正在处理…").assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf(setOf(Storage.WEBDAV)), submissions) }
        ui.runOnIdle { state = state.copy(progress = null, error = "本机数据尚未清除。请检查 WebDAV 登录状态和删除权限后重试。") }
        ui.onNodeWithText("本机数据尚未清除", substring = true).assertIsDisplayed()
        ui.onNodeWithContentDescription("加载中").assertDoesNotExist()
        ui.onNodeWithText("清除并删除副本").assertIsDisplayed().assertIsEnabled()
    }
}
