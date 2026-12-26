package com.asmrplayer.android.online

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.asmrplayer.android.library.LibraryIndex
import com.asmrplayer.android.security.TokenCipher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfficialMirrorTest {
    @Test fun encryptedAccountMovesOnlyAmongOfficialMirrorsAndSignsOutEverywhere() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName.endsWith(".uitest"))
        val context = object : android.content.ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("mirror-test-$name", mode)
        }
        val prefs = context.getSharedPreferences("online-account", Context.MODE_PRIVATE)
        val base = ProviderAccount.DEFAULT_BASE
        val other = "https://api.asmr.one"
        val custom = "https://api.asmr.one.example.org"
        val key = "token:" + LibraryIndex.id(base)
        val http = HttpTransport(true)
        try {
            val encrypted = TokenCipher("asmr-online-token-v1").encrypt("fixture-session", base)
            check(prefs.edit().clear().putString("base", other).putString(key, encrypted)
                .putString("name:$key", "listener").putString("scope:$key", "fixture-scope").commit())
            val account = ProviderAccount(context, http)
            for (origin in ProviderAccount.OFFICIAL_BASES) {
                account.setApiBase(origin)
                assertEquals("listener", account.state.value.accountName)
                assertEquals("fixture-scope", account.state.value.cacheScope)
                assertEquals("Bearer fixture-session", account.headers(origin)["Authorization"])
            }
            assertTrue(account.headers(custom).isEmpty())
            account.setApiBase(custom)
            assertFalse(account.state.value.hasToken)
            account.setToken("private-source")
            account.setApiBase(other)
            val restored = ProviderAccount(context, http)
            assertEquals("listener", restored.state.value.accountName)
            restored.setToken("replacement")
            restored.setApiBase(base)
            assertNotEquals("fixture-scope", restored.state.value.cacheScope)
            assertEquals("Bearer replacement", restored.headers(base)["Authorization"])
            restored.setToken(null)
            for (origin in ProviderAccount.OFFICIAL_BASES) {
                restored.setApiBase(origin)
                assertFalse(restored.state.value.hasToken)
                assertTrue(restored.headers(origin).isEmpty())
            }
            assertEquals("Bearer private-source", restored.headers(custom)["Authorization"])
        } finally {
            prefs.edit().clear().commit()
        }
    }
}
