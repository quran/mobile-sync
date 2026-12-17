package com.quran.shared.auth.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AuthConfigTest {

    @Test
    fun `prelive environment uses prelive base url`() {
        val config = AuthConfig(
            environment = AuthEnvironment.PRELIVE,
            clientId = "client-id"
        )

        assertEquals("https://prelive-oauth2.quran.foundation", config.baseUrl)
        assertEquals("https://prelive-oauth2.quran.com/oauth2/auth", config.authorizationEndpoint)
        assertEquals("https://prelive-oauth2.quran.foundation/oauth2/token", config.tokenEndpoint)
        assertEquals("https://prelive-oauth2.quran.foundation/oauth2/sessions/logout", config.endSessionEndpoint)
        assertEquals("https://prelive-oauth2.quran.foundation/oauth2/revoke", config.revocationEndpoint)
    }

    @Test
    fun `production environment uses production base url`() {
        val config = AuthConfig(
            environment = AuthEnvironment.PRODUCTION,
            clientId = "client-id"
        )

        assertEquals("https://oauth2.quran.foundation", config.baseUrl)
        assertEquals("https://oauth2.quran.com/oauth2/auth", config.authorizationEndpoint)
        assertEquals("https://oauth2.quran.foundation/oauth2/token", config.tokenEndpoint)
        assertEquals("https://oauth2.quran.foundation/oauth2/sessions/logout", config.endSessionEndpoint)
        assertEquals("https://oauth2.quran.foundation/oauth2/revoke", config.revocationEndpoint)
    }

    @Test
    fun `blank client id fails fast`() {
        assertFailsWith<IllegalArgumentException> {
            AuthConfig(
                environment = AuthEnvironment.PRELIVE,
                clientId = ""
            )
        }
    }
}
