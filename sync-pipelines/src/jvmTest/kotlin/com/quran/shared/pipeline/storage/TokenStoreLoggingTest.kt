package com.quran.shared.pipeline.storage

import kotlinx.coroutines.test.runTest
import org.publicvalue.multiplatform.oidc.tokenstore.SettingsKey
import org.publicvalue.multiplatform.oidc.tokenstore.SettingsStore
import org.publicvalue.multiplatform.oidc.tokenstore.SettingsTokenStore
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class TokenStoreLoggingTest {
    @Test
    fun `a malformed stored response never prints the token to stdout`() = runTest {
        val settings = TestSettings()
        settings.put(SettingsKey.TOKENS.name, """{"access_token":"private-token","expires_in":}""")
        val store = tokenStore(settings)

        val output = captureOutput { assertNull(store.getTokenResponse()) }

        assertFalse("private-token" in output, "The token store printed part of the malformed token response")
    }

    @Test
    fun `storage errors cannot print their messages`() = runTest {
        val store = tokenStore(object : TestSettings() {
            override suspend fun get(key: String): String = error("private-read")
            override suspend fun put(key: String, value: String) = error("private-write $value")
            override suspend fun remove(key: String) = error("private-remove")
        })

        val output = captureOutput {
            assertNull(store.getTokenResponse())
            store.saveTokens("private-access", "private-refresh", "private-id")
            store.removeTokens()
        }

        assertFalse("private-" in output, "The token store printed the underlying storage exception")
    }

    @Test
    fun `the existing token store and the protected one can read each other's records`() = runTest {
        val settings = TestSettings()
        val original = SettingsTokenStore(settings)
        original.saveTokens("access", "refresh", "id")

        val store = tokenStore(settings)
        assertEquals(original.getTokenResponse(), store.getTokenResponse())
        store.saveTokens("new-access", "new-refresh", "new-id")
        assertEquals("new-refresh", original.getRefreshToken())
        assertEquals("new-id", original.getIdToken())
        assertEquals("new-access", original.getAccessToken())
        store.removeTokens()
        assertNull(original.getTokenResponse())
    }

    @Test
    fun `malformed tokens still allow the OIDC store to migrate legacy keys`() = runTest {
        val settings = TestSettings()
        settings.put(SettingsKey.TOKENS.name, "private-malformed")
        settings.put(SettingsKey.ACCESSTOKEN.name, "legacy-access")
        settings.put(SettingsKey.REFRESHTOKEN.name, "legacy-refresh")

        val output = captureOutput {
            val store = tokenStore(settings)
            assertEquals("legacy-access", store.getAccessToken())
            assertEquals("legacy-refresh", store.getRefreshToken())
        }

        assertFalse("private-" in output)
        assertNull(settings.get(SettingsKey.ACCESSTOKEN.name))
        assertEquals("legacy-access", SettingsTokenStore(settings).getAccessToken())
    }

    private suspend fun captureOutput(block: suspend () -> Unit): String {
        val previous = System.out
        val output = ByteArrayOutputStream()
        PrintStream(output).use {
            try {
                System.setOut(it)
                block()
            } finally {
                System.setOut(previous)
            }
        }
        return output.toString()
    }

    private open class TestSettings : SettingsStore {
        private val values = mutableMapOf<String, String>()
        override suspend fun get(key: String): String? = values[key]
        override suspend fun put(key: String, value: String) { values[key] = value }
        override suspend fun remove(key: String) { values.remove(key) }
        override suspend fun clear() = values.clear()
    }
}
