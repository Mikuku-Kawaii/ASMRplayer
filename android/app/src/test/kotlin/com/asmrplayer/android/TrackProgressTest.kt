package com.asmrplayer.android

import com.asmrplayer.android.ui.TrackProgress
import com.asmrplayer.android.ui.trackProgress
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class TrackProgressTest {
    @Test fun savedProgressAndDurationFallbacks() {
        assertEquals("时长 10:00", TrackProgress(0,600000,false).at(null).description)
        assertNull(TrackProgress(0,600000,false).at(null).fraction)
        val long = TrackProgress(3601000,7202000,false).at(null)
        assertEquals("听到 1:00:01，时长 2:00:02", long.description)
        assertEquals(.5f, long.fraction!!, .0001f)
        val unknown = TrackProgress(85000,0,false).at(null)
        assertEquals("听到 01:25，时长未知", unknown.description)
        assertNull(unknown.fraction)
        assertEquals("已听完，时长 01:20", TrackProgress(0,80000,true).at(null).description)
        assertNull(TrackProgress(80000,80000,true).at(null).fraction)
        assertEquals(1f, TrackProgress(89000,80000,false).at(null).fraction!!, 0f)
    }

    @Test fun onlyTheCurrentQueueOccurrenceUsesTheLiveClock() {
        val clock = MutableStateFlow(14000L)
        val state = PlayerScreenState(connected = true, duration = 70000)
        val active = state.trackProgress(true, clock, 35000, 0, 49000, true)
        val other = state.trackProgress(false, clock, 35000, 0, 49000, true)
        assertEquals("听到 00:14，时长 01:10", active.at(active.live?.value).description)
        assertEquals("已听完，时长 00:35", other.at(other.live?.value).description)
        val ended = state.copy(ended = true).trackProgress(true, clock, null, 0, null, false)
        assertEquals("已听完，时长 01:10", ended.at(ended.live?.value).description)
    }
}
