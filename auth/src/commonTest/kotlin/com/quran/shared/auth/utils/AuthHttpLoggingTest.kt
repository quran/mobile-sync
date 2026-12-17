package com.quran.shared.auth.utils

import com.quran.shared.auth.di.AuthModule
import com.quran.shared.logging.MobileSyncLogDetail
import com.quran.shared.logging.MobileSyncLogSeverity
import com.quran.shared.logging.MobileSyncLogging
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.parameters
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AuthHttpLoggingTest {
    private val messages = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        MobileSyncLogging.configure(sink = { _, _, _ -> }, minSeverity = MobileSyncLogSeverity.VERBOSE)
    }

    @Test
    fun `token refreshes stay summary only in both modes`() = runTest {
        val client = AuthModule.createAuthHttpClient(
            json = Json,
            engine = MockEngine {
                respond(
                    content = """{"access_token":"new-access","id_token":"new-id","refresh_token":"new-refresh",""" +
                        """"token_type":"Bearer","expires_in":3600}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
            }
        )

        for (detail in MobileSyncLogDetail.entries) {
            messages.clear()
            MobileSyncLogging.configure(
                sink = { _, _, message -> messages += message },
                minSeverity = MobileSyncLogSeverity.VERBOSE,
                detail = detail
            )
            client.submitForm(
                url = "https://auth.example.com/oauth2/token?state=private-state",
                formParameters = parameters {
                    append("grant_type", "refresh_token")
                    append("client_id", "quran-ios")
                    append("refresh_token", "old-refresh")
                    append("scope", "openid")
                    append("code_verifier", "private-verifier")
                    append("code", "private-code")
                    append("unknown_field", "other-private-data")
                }
            ) {
                header(HttpHeaders.Authorization, "Basic client-credentials")
                header(HttpHeaders.Cookie, "private-cookie")
            }.bodyAsText()

            assertEquals(2, messages.size)
            assertEquals("--> POST /oauth2/token", messages.first())
            assertTrue(Regex("""<-- 200 POST /oauth2/token \(\d+ms\)""").matches(messages.last()), messages.last())
        }
    }
}
