package com.asmrplayer.android.sync

import org.junit.Assert.*
import org.junit.Test

class DeviceResetTest {
    private val device = "783f3c16-62be-420d-bcc4-41297873fb20"
    private val plan = ResetPlan(device, mapOf(Storage.WEBDAV to null, Storage.SUPABASE to null), 1)
    private val calls = mutableListOf<String>()

    private fun runReset(selected: Set<Storage>, current: ResetPlan = plan, failed: Storage? = null, accepted: Boolean = true) {
        clearDeviceData(plan, selected, { current }, {}, { id, target ->
            assertEquals(device, target)
            calls += id.name
            if (id == failed) error("sensitive transport message")
        }, { calls += "local"; accepted })
    }

    @Test fun defaultWorksOfflineWithoutAnAccountOrJournal() {
        clearDeviceData(null, emptySet(), { error("journal") }, {}, { _, _ -> error("network") },
            { calls += "local"; true })
        assertEquals(listOf("local"), calls)
    }

    @Test fun clearsLocallyOnlyAfterSelectedServicesSucceed() {
        runReset(setOf(Storage.SUPABASE))
        assertEquals(listOf("SUPABASE", "local"), calls)
    }

    @Test fun changingEvenAnIdenticallyMaskedBindingOrDeviceInvalidatesConfirmation() {
        for (stale in listOf(plan.copy(device = null), plan.copy(bindingGeneration = 2), plan.copy(device = "different"))) {
            assertThrows(ResetFailed::class.java) { runReset(setOf(Storage.WEBDAV), current = stale) }
        }
        assertThrows(ResetFailed::class.java) { runReset(setOf(Storage.GITHUB)) }
        assertTrue(calls.isEmpty())
    }

    @Test fun partialFailureLeavesLocalDataAloneAndExplainsWhatWasProcessed() {
        val failure = assertThrows(ResetFailed::class.java) {
            runReset(linkedSetOf(Storage.WEBDAV, Storage.SUPABASE), failed = Storage.SUPABASE)
        }
        assertEquals(listOf("WEBDAV", "SUPABASE"), calls)
        assertTrue(failure.explanation.contains("已处理 WebDAV"))
        assertTrue(failure.explanation.contains("Supabase"))
        assertFalse(failure.explanation.contains("sensitive"))
    }

    @Test fun rejectedSystemRequestDoesNotReportSuccess() {
        val failure = assertThrows(ResetFailed::class.java) { runReset(setOf(Storage.WEBDAV), accepted = false) }
        assertTrue(failure.explanation.contains("系统未接受"))
        assertTrue(failure.explanation.contains("已处理 WebDAV"))
    }

    @Test fun rejectsNonDeviceFileTargets() {
        for (id in listOf("", "../other", "asmr-player-sync-v1.json", "$device/..", "legacy")) {
            assertThrows(IllegalArgumentException::class.java) { deviceFileForDeletion(id) }
        }
    }
}
