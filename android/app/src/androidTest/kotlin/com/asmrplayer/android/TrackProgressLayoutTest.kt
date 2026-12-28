package com.asmrplayer.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.asmrplayer.android.ui.TrackProgress
import com.asmrplayer.android.ui.TrackProgressLine
import com.asmrplayer.android.ui.playerColors
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class TrackProgressLayoutTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun totalsAlignAcrossCompletionAndPartialProgressAndClockUpdates() {
        val clock = MutableStateFlow(12000L)
        ui.runOnUiThread { ui.activity.setContent {
            MaterialTheme(colorScheme = playerColors(true)) {
                Surface {
                    Column(Modifier.width(250.dp).padding(12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        TrackProgressLine(TrackProgress(0,607000,true))
                        TrackProgressLine(TrackProgress(512000,607000,false))
                        TrackProgressLine(TrackProgress(0,607000,false,clock))
                        TrackProgressLine(TrackProgress(85000,0,false))
                    }
                }
            }
        } }
        ui.onNodeWithContentDescription("已听完，时长 10:07").assertIsDisplayed()
        ui.onNodeWithContentDescription("听到 01:25，时长未知").assertIsDisplayed()
        val ends = ui.onAllNodesWithText("10:07", useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(3, ends.size)
        val done = ui.onNodeWithText("已听完",useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(done.center.y, ends.first().boundsInRoot.center.y, 1f)
        assertTrue(done.right < ends.first().boundsInRoot.left)
        ends.drop(1).forEach { assertEquals(ends.first().boundsInRoot.left, it.boundsInRoot.left, 1f) }
        ui.runOnIdle { clock.value = 194000 }
        ui.onNodeWithContentDescription("听到 03:14，时长 10:07").assertIsDisplayed()
    }

    @Test fun longTimesWrapWithoutClippingAtLargeFontScale() {
        ui.runOnUiThread { ui.activity.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.6f)) {
                Column(Modifier.width(174.dp)) {
                    TrackProgressLine(TrackProgress(3723000,4499000,false))
                }
            }
        } }
        ui.onNodeWithText("1:02:03",useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("1:14:59",useUnmergedTree = true).assertIsDisplayed()
    }
}
