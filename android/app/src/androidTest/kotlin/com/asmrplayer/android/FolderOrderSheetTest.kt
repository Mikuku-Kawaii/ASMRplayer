package com.asmrplayer.android

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.util.UnstableApi
import com.asmrplayer.android.data.*
import com.asmrplayer.android.ui.FolderOrderSheet
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@UnstableApi
class FolderOrderSheetTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun chooseModeMoveAndPersistPerWork() {
        check(ui.activity.packageName.endsWith(".uitest"))
        val tracks = listOf("WAV", "WAV/录像文件", "特典").mapIndexed { index, path ->
            VersionDetail("v$index", "t$index", "test", "01.wav", path, "wav", true)
        }
        val store = WorkOrderStore(ui.activity)
        val prefs = FilePreferences()
        val key = "folder-order-ui-test"
        try {
            ui.runOnUiThread { ui.activity.setContent {
                MaterialTheme {
                    FolderOrderSheet(tracks, prefs, WorkOrder(), {}) { store.save(key, it) }
                }
            } }
            ui.onNodeWithText("按偏好持续").performClick()
            ui.onNodeWithText("播放 2 个目录 · 跳过 1 个").assertExists()
            ui.onNodeWithText("特典").performScrollTo().performClick()
            val actions = ui.onNodeWithContentDescription("长按拖动 WAV/录像文件").performScrollTo()
                .fetchSemanticsNode().config[SemanticsActions.CustomActions]
            ui.runOnIdle { assertTrue(actions.first { it.label == "上移" }.action()) }
            ui.onNodeWithText("保存").performClick()
            ui.waitForIdle()
            val saved = WorkOrderStore(ui.activity).read(key)
            assertEquals(ContinuationMode.Preferred, saved.mode)
            assertEquals(listOf("v1", "v0", "v2"), FolderSequence.plan(tracks, prefs, saved).ids)
            assertEquals(WorkOrder(), store.read("$key-other"))
            // Exercise the touch gesture as well as the screen-reader move action.
            val handle = ui.onNodeWithContentDescription("长按拖动 WAV/录像文件")
            val next = ui.onNodeWithContentDescription("长按拖动 WAV")
            val distance = next.fetchSemanticsNode().boundsInRoot.center.y - handle.fetchSemanticsNode().boundsInRoot.center.y
            assertTrue(distance > 0)
            handle.performTouchInput {
                down(center)
                advanceEventTime(800)
                moveBy(Offset(0f, distance))
                up()
            }
            ui.onNodeWithText("保存").performClick()
            ui.waitForIdle()
            assertEquals(listOf("v0", "v1", "v2"), FolderSequence.plan(tracks, prefs, store.read(key)).ids)
            ui.onNodeWithText("恢复自动排序").performClick()
            ui.onNodeWithText("保存").performClick()
            ui.waitForIdle()
            assertEquals(WorkOrder(mode = ContinuationMode.Preferred), store.read(key))
        } finally {
            store.save(key, WorkOrder())
        }
    }
}
