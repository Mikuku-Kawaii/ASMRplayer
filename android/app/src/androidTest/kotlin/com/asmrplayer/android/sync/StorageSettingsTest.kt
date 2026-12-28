package com.asmrplayer.android.sync

import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.asmrplayer.android.MainActivity
import com.asmrplayer.android.data.AndroidBackend
import com.asmrplayer.android.ui.SyncPage
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

@androidx.media3.common.util.UnstableApi
class StorageSettingsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun switchesActiveStoreAndDiscardsUnsubmittedGistToken() {
        assumeTrue(ui.activity.packageName.endsWith(".drivetest"))
        val repo = AndroidBackend.get(ui.activity).sync
        ui.activity.getSharedPreferences("sync-selection",android.content.Context.MODE_PRIVATE)
            .edit().putString("provider","GOOGLE").commit()
        org.junit.Assert.assertEquals(Storage.GITHUB,repo.status().provider)
        repo.select(Storage.WEBDAV)
        try {
            ui.runOnUiThread {
                val model=androidx.lifecycle.ViewModelProvider(ui.activity)[com.asmrplayer.android.PlayerViewModel::class.java]
                ui.activity.setContent { SyncPage(model) }
            }
            fun choose(from: String, to: String) {
                ui.onNode(hasText("存储方式") and hasText(from)).performScrollTo().performClick()
                ui.onNodeWithText(to).performClick()
                ui.waitUntil(5000) { ui.onAllNodes(hasText("存储方式") and hasText(to)).fetchSemanticsNodes().isNotEmpty() }
            }
            ui.waitUntil(5000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 3 }
            val url = ui.onAllNodes(hasSetTextAction())[0]
            val hint = "自动在此地址下创建或复用 ASMRplayer 文件夹。若地址已指向该文件夹，则直接使用。"
            ui.onNodeWithText(hint).assertExists()
            for (address in listOf("https://example.test/storage/user/", "https://nas.example.test:9443/fs/ASMRplayer/")) {
                url.performTextReplacement(address)
                ui.onNodeWithText(hint).assertExists()
                ui.onNodeWithText("用户名").assertExists()
                ui.onNodeWithText("请勿填写应用名称", substring = true).assertExists()
                ui.onNodeWithText("密码或应用密码").assertExists()
                ui.onNodeWithText("服务商要求应用密码", substring = true).assertExists()
            }
            url.performTextReplacement("https://dav.jianguoyun.com/dav/")
            ui.onNodeWithText("坚果云账号邮箱").assertExists()
            ui.onNodeWithText("第三方应用密码").assertExists()
            choose("WebDAV","GitHub Gist")
            ui.waitUntil(5000) { ui.onAllNodes(hasText("使用访问令牌") and isEnabled()).fetchSemanticsNodes().size==1 }
            ui.onNodeWithText("使用访问令牌").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            ui.waitUntil(5000) {ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size==1}
            ui.onNode(hasSetTextAction()).performScrollTo().performTextInput("fixture")
            ui.onNodeWithText("绑定 GitHub 并同步").assertIsEnabled()
            choose("GitHub Gist","OneDrive")
            ui.onNodeWithText("GitHub 访问令牌").assertDoesNotExist()
            choose("OneDrive","GitHub Gist")
            ui.onNodeWithText("登录 GitHub 并同步").assertIsEnabled()
            ui.waitUntil(5000) { ui.onAllNodes(hasText("使用访问令牌") and isEnabled()).fetchSemanticsNodes().size==1 }
            ui.onNodeWithText("使用访问令牌").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            ui.waitUntil(5000) {ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size==1}
            ui.onNodeWithText("绑定 GitHub 并同步").assertIsNotEnabled()
        } finally { repo.select(Storage.WEBDAV) }
    }
}
