package com.asmrplayer.android.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoSyncPolicyTest {
    @Test fun defaultIntervalsSeparateProgressFromCloudChecks() {
        val p = AutoSyncPolicy()
        assertEquals(300_000L, p.positionDelay(0))
        assertEquals(30_000L, p.peerDelay(0))
        assertEquals(60_000L, p.peerDelay(1))
        assertEquals(30, p.intervalMinutes)
    }

    @Test fun delaysRespectEarlierCheckpointsAndSlowPollingDuringFailures() {
        val p = AutoSyncPolicy(positionIntervalMinutes=2, peerIntervalSeconds=120)
        assertEquals(90_000L, p.positionDelay(30_000L))
        assertEquals(0L, p.positionDelay(290_000L))
        assertEquals(120_000L, p.positionDelay(-50_000L))
        assertEquals(120_000L, p.peerDelay(0))
        assertEquals(240_000L, p.peerDelay(5))
        assertEquals(8_000L, p.copy(peerIntervalSeconds=8).peerDelay(0))
    }
}
