package com.asmrplayer.android

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.TextView
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.asmrplayer.android.data.*
import com.asmrplayer.android.online.OnlineFixtureServer
import com.asmrplayer.android.playback.FloatingSubtitleWindow
import com.asmrplayer.android.subtitles.BilingualSubtitles
import com.asmrplayer.android.subtitles.SubtitleCue
import com.asmrplayer.android.subtitles.SubtitleTimeline
import com.asmrplayer.android.ui.PlayerApp
import com.asmrplayer.android.ui.SubtitleExcerpt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@UnstableApi
@RunWith(AndroidJUnit4::class)
class FloatingSubtitleTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun longExcerptFitsBothLanguagesWithoutEllipses() {
        val first = "きょうはよく晴れています。".repeat(6) + "おわり"
        val second = "今天是晴朗的一天。".repeat(8) + "末尾"
        fun timeline(text: String) = SubtitleTimeline(listOf(SubtitleCue(0, 1000, text)))
        val subtitles = BilingualSubtitles(SubtitlePreference("v", "a", "b"), timeline(first), timeline(second))
        ui.runOnUiThread {
            ui.activity.setContent {
                Box(Modifier.size(276.dp, 168.dp)) { SubtitleExcerpt(subtitles, 300) }
            }
        }
        for (value in listOf(first, second)) {
            val node = ui.onNodeWithText(value, useUnmergedTree = true).assertIsDisplayed()
            val results = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            val layout = results.single()
            assertFalse(layout.hasVisualOverflow)
            assertTrue(layout.lineCount > 2)
            assertEquals(value.length, layout.getLineEnd(layout.lineCount - 1))
            assertTrue(node.fetchSemanticsNode().boundsInRoot.height + 1 >= layout.size.height)
        }
    }

    @Test fun longFloatingTextFitsAndShortTextRecoversItsSize() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(Build.VERSION.SDK_INT >= 29 && app.packageName.endsWith(".uitest") && Settings.canDrawOverlays(app))
        val window = FloatingSubtitleWindow(app, AndroidBackend.get(app).floatingSubtitles)
        fun show(value: String): TextView {
            ui.runOnUiThread { window.show(value) }
            ui.waitForIdle()
            return ui.runOnUiThread {
                WindowInspector.getGlobalWindowViews().filterIsInstance<TextView>().single { it.text.toString() == value }
            }
        }
        try {
            val preferred = show("短句").textSize
            val longText = "没有空格的测试长句".repeat(68) + "\n" + "译文".repeat(52) + "末尾"
            val view = show(longText)
            ui.runOnUiThread {
                val layout = view.layout
                assertTrue(layout.lineCount > 5)
                assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
                assertEquals(longText.length, layout.getLineEnd(layout.lineCount - 1))
                assertTrue(layout.height + view.paddingTop + view.paddingBottom <= view.height)
                assertTrue(view.textSize < preferred)
            }
            assertEquals(preferred, show("下一句").textSize, .1f)
        } finally { ui.runOnUiThread { window.hide() } }
    }

    @Test fun returningWithoutOverlayPermissionLeavesSwitchOff() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext
        assumeTrue(app.packageName.endsWith(".uitest") && !Settings.canDrawOverlays(app))
        val settings = AndroidBackend.get(app).floatingSubtitles
        ui.runOnUiThread {
            settings.setEnabled(false)
            ui.activity.setContent {
                com.asmrplayer.android.ui.FloatingSubtitleToggle(settings, false, LibraryToolsState())
            }
        }
        ui.onNodeWithText("悬浮字幕").assertIsOff().performClick()
        ui.waitUntil(10_000) { !settings.foreground.value }
        runner.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        ui.waitUntil(10_000) { settings.foreground.value && settings.error.value != null }
        ui.onNodeWithText("悬浮字幕").assertIsOff()
        assertFalse(settings.enabled.value)
    }

    @Test fun moreSwitchFollowsPlayerInBackgroundAndReleasesWindow() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(Build.VERSION.SDK_INT >= 29 && app.packageName.endsWith(".uitest") && Settings.canDrawOverlays(app))
        val backend = AndroidBackend.get(app)
        val model = ui.runOnUiThread { ViewModelProvider(ui.activity)[PlayerViewModel::class.java] }
        val oldBase = backend.online.account.state.value.apiBase
        val script = File.createTempFile("caption", ".lrc", app.cacheDir)
        val settings = backend.floatingSubtitles
        val initial = settings.options.value
        val defaults = com.asmrplayer.android.subtitles.FloatingPreferences()
        fun caption(): TextView? = WindowInspector.getGlobalWindowViews().filterIsInstance<TextView>().singleOrNull {
            (it.layoutParams as? WindowManager.LayoutParams)?.type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        fun expectLine(value: String?) {
            ui.waitUntil(10_000) { ui.runOnUiThread { caption()?.text?.toString() == value } }
        }
        OnlineFixtureServer(durationSeconds = 120, sampleRate = 8000).use { server ->
            server.secondTrack = true
            try {
                settings.setEnabled(false)
                settings.update(defaults)
                val imported = runBlocking {
                    backend.online.account.setApiBase(server.base)
                    backend.online.importWork("123456").also {
                        val version = it.versionIds.first()
                        script.writeText("[00:00.00]第一句\n[01:00.00]第二句")
                        val dao = backend.database.library()
                        dao.putSubtitle(SubtitleSource(script.name, version, null, script.name,
                            Uri.fromFile(script).toString(), script.name, "lrc"))
                        dao.putSubtitlePreference(SubtitlePreference(version, script.name))
                        backend.library.setRating(it.workId, "SAFE")
                        backend.library.setContentFilter(false, true)
                    }
                }
                ui.runOnUiThread {
                    ui.activity.setContent { PlayerApp(model, playerRequest = 1) }
                    model.playGroup(imported.versionIds, fromStart = true)
                }
                ui.waitUntil(15_000) { model.screenState.value.playing && model.tools.state.value.subtitles?.original != null }
                ui.onNodeWithText("更多").performClick()
                ui.onNodeWithText("悬浮字幕").performScrollTo().assertIsOff().performClick()
                ui.waitUntil(5_000) { settings.enabled.value }
                assertTrue(app.getSharedPreferences("listening-ui", Context.MODE_PRIVATE).getBoolean("floating-subtitles", false))
                expectLine(null)
                ui.runOnUiThread { settings.update(defaults.copy(always = true)) }
                expectLine("第一句")
                val small = ui.runOnUiThread { requireNotNull(caption()).textSize }
                ui.runOnUiThread { settings.update(defaults.copy(always = true, sizeSp = 30, background = false)) }
                ui.waitUntil(5_000) { ui.runOnUiThread {
                    caption()?.let { it.background == null && it.textSize > small && it.shadowRadius > 0 } == true
                } }
                ui.runOnUiThread { settings.update(defaults) }
                expectLine(null)
                ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                expectLine("第一句")
                ui.runOnUiThread { assertTrue(requireNotNull(caption()).background != null) }
                ui.runOnUiThread {
                    val view = requireNotNull(caption())
                    val down = android.os.SystemClock.uptimeMillis()
                    fun send(action: Int, x: Float, y: Float) {
                        val event = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, x, y, 0)
                        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    send(android.view.MotionEvent.ACTION_DOWN, 50f, 50f)
                    send(android.view.MotionEvent.ACTION_MOVE, -4000f, -4000f)
                    send(android.view.MotionEvent.ACTION_UP, -4000f, -4000f)
                    assertEquals(0f, settings.x)
                    assertEquals(0f, settings.y)
                }
                ui.runOnUiThread { model.seek(65_000) }
                expectLine("第二句")
                ui.runOnUiThread { model.togglePlayback() }
                expectLine(null)
                ui.runOnUiThread { settings.update(defaults.copy(keepPaused = true)) }
                expectLine("第二句")
                ui.runOnUiThread { settings.update(defaults) }
                expectLine(null)
                ui.runOnUiThread { model.togglePlayback() }
                expectLine("第二句")
                runBlocking { backend.library.setRating(imported.workId, "NSFW") }
                expectLine(null)
                runBlocking { backend.library.setRating(imported.workId, "SAFE") }
                expectLine("第二句")
                ui.runOnUiThread { model.select(1) }
                ui.waitUntil(10_000) { model.tools.state.value.versionId == imported.versionIds[1] &&
                    !model.tools.state.value.subtitleBusy }
                expectLine(null)
                ui.runOnUiThread { model.select(0) }
                expectLine("第一句")
                ui.runOnUiThread { requireNotNull(caption()).performLongClick() }
                ui.waitUntil(5_000) { !settings.enabled.value }
                expectLine(null)
                ui.runOnUiThread { settings.setEnabled(true) }
                expectLine("第一句")
                ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                expectLine(null)
                ui.onNodeWithText("悬浮字幕").performScrollTo().assertIsOn().performClick()
                ui.waitUntil(5_000) { !settings.enabled.value }
                ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                assertNull(ui.runOnUiThread { caption() })
                ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            } finally {
                ui.runOnUiThread { settings.setEnabled(false); settings.update(initial); model.stop() }
                runBlocking { backend.online.account.setApiBase(oldBase) }
                script.delete()
            }
        }
    }
}
