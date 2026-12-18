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
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuthHttpLoggingTest {
    private val messages = mutableListOf<String>()

    @AfterTest
    fun tearDown() {
        MobileSyncLogging.configure(sink = { _, _, _ -> }, minSeverity = MobileSyncLogSeverity.VERBOSE)
    }

    @Test
    fun `only full records OAuth error fields and never reflected tokens or raw response data`() = runTest {
        var description = "The refresh token was revoked."
        val client = AuthModule.createAuthHttpClient(Json, MockEngine {
            respond(
                """{"error":"invalid_grant","error_description":"$description","access_token":"private-access","state":"private-state"}""",
                HttpStatusCode.BadRequest,
                headersOf(HttpHeaders.ContentType, "application/json")
            )
        })
        val safe = listOf("The refresh token was revoked.", "Invalid%20scope+requested")
        val sensitive = listOf(
            "Rejected private-refresh+/==",
            "Rejected private-refresh%2B%2F%3D%3D",
            "Rejected private-refresh%2b%2f%3d%3d with bad escape %",
            "Bearer+private-cred",
            "access_token%3Dprivate-cred",
            "com.quran.oauth%3A%2F%2Fcallback%3Fcode%3Dprivate-code",
            "https%3A%2F%2Fexample.org%2Fprivate-callback",
            "Bearer private-token"
        )
        for (detail in MobileSyncLogDetail.entries) {
            MobileSyncLogging.configure({ _, _, message -> messages += message }, MobileSyncLogSeverity.DEBUG, detail)
            for (value in safe + sensitive) {
                messages.clear()
                description = value
                val response = client.submitForm(
                    "https://example.org/oauth2/token",
                    parameters { append("refresh_token", "private-refresh+/==") }
                )
                assertTrue("private-access" in response.bodyAsText())
                val log = messages.joinToString()
                assertEquals(detail == MobileSyncLogDetail.FULL, "invalid_grant" in log, log)
                assertEquals(detail == MobileSyncLogDetail.FULL && value in safe, value in log, log)
                assertFalse("private-" in log, log)
            }
        }
    }

    @Test
    fun `full filters equivalent form encodings of OAuth credentials and client IDs`() = runTest {
        val basic = Base64.encode("app:private-basic+/==".encodeToByteArray())
        val client = AuthModule.createAuthHttpClient(Json, MockEngine { request ->
            val error = if (request.headers[HttpHeaders.Authorization] == null) {
                """{"error":"private-refresh%2b%2f%3d%3d","error_description":"Rejected private-client"}"""
            } else {
                """{"error":"invalid_client","error_description":"Rejected private-basic%2b%2F%3D%3d"}"""
            }
            respond(error, HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        MobileSyncLogging.configure(
            { _, _, message -> messages += message }, MobileSyncLogSeverity.DEBUG, MobileSyncLogDetail.FULL
        )
        client.submitForm(
            "https://example.org/oauth2/token",
            parameters {
                append("refresh_token", "private-refresh+/==")
                append("client_id", "private-client")
            }
        ).bodyAsText()
        client.submitForm("https://example.org/oauth2/token") {
            header(HttpHeaders.Authorization, "Basic $basic")
        }.bodyAsText()
        client.close()

        val errors = messages.filter { "error_description" in it }
        assertEquals(2, errors.size)
        assertTrue(errors.first().endsWith("""{"error":"[redacted]","error_description":"[redacted]"}"""))
        assertTrue(errors.last().endsWith("""{"error":"invalid_client","error_description":"[redacted]"}"""))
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
