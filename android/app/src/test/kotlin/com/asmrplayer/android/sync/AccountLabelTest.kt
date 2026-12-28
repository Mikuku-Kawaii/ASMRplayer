package com.asmrplayer.android.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountLabelTest {
    @Test fun onlyTheInitialAndEmailDomainReachTheSettingsRow() {
        assertEquals("l•••@example.com", maskedAccount(" listen+android@example.com "))
        assertEquals("用•••", maskedAccount("用户名"))
        assertEquals("u•••", maskedAccount("user@server.local/path"))
        assertNull(maskedAccount("    "))
    }
}
