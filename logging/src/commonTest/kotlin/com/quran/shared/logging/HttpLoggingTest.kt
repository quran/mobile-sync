package com.quran.shared.logging

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HttpLoggingTest {
    private val entries = mutableListOf<Pair<MobileSyncLogSeverity, String>>()

    private fun configure(minSeverity: MobileSyncLogSeverity) {
        MobileSyncLogging.configure(
            sink = { severity, tag, message ->
                assertEquals("TestHttp", tag)
                entries += severity to message.replace(Regex(""" \(\d+ms\)"""), "")
            },
            minSeverity = minSeverity
        )
    }

    @AfterTest
    fun tearDown() {
        MobileSyncLogging.configure(sink = { _, _, _ -> }, minSeverity = MobileSyncLogSeverity.VERBOSE)
    }

    @Test
    fun `even verbose logs only the route method and numeric status without reading or changing the body`() = runTest {
        val response = """{"email":"private@example.com","notes":["${"x".repeat(20_000)}"]}"""
        val client = HttpClient(MockEngine {
            respond(
                response,
                status = HttpStatusCode(200, "private status"),
                headers = headersOf(HttpHeaders.SetCookie, "private cookie")
            )
        }) {
            installHttpLogging(tag = "TestHttp")
        }

        for (level in listOf(MobileSyncLogSeverity.INFO, MobileSyncLogSeverity.DEBUG, MobileSyncLogSeverity.VERBOSE)) {
            configure(level)
            entries.clear()
            val result = client.post("https://private.example.com/user-info/v1/sync?code=private#fragment") {
                header(HttpHeaders.Authorization, "Bearer private")
                header("x-auth-token", "private")
                header("x-client-id", "private")
                header("X-Custom", "private")
                contentType(ContentType.Application.Json)
                setBody("""{"name":"Private collection","body":"Private note"}""")
            }.bodyAsText()
            assertEquals(response, result)
            assertEquals(
                listOf(
                    MobileSyncLogSeverity.INFO to "--> POST /v1/sync",
                    MobileSyncLogSeverity.INFO to "<-- 200 POST /v1/sync"
                ),
                entries
            )
        }
    }

    @Test
    fun `a profile error response hides its status text headers and body`() = runTest {
        configure(MobileSyncLogSeverity.DEBUG)
        val client = HttpClient(MockEngine {
            respond("private error", HttpStatusCode(401, "private error"), headersOf("Location", "app://login?code=secret"))
        }) {
            installHttpLogging(tag = "TestHttp")
        }

        client.get("https://private.example.com/auth/v1/users/profile?account=secret").bodyAsText()

        assertEquals(
            listOf(
                MobileSyncLogSeverity.INFO to "--> GET /v1/users/profile",
                MobileSyncLogSeverity.INFO to "<-- 401 GET /v1/users/profile"
            ),
            entries
        )
    }

    @Test
    fun `unknown paths and methods never echo arbitrary input`() = runTest {
        configure(MobileSyncLogSeverity.DEBUG)
        val client = HttpClient(MockEngine { respond("ok") }) {
            installHttpLogging(tag = "TestHttp")
        }

        client.request("https://example.com/secret-path?token=secret") { method = HttpMethod("SECRET") }

        assertEquals(listOf("--> OTHER other", "<-- 200 OTHER other"), entries.map { it.second })
    }

    @Test
    fun `failed calls hide urls messages and nested causes without changing the failure`() = runTest {
        configure(MobileSyncLogSeverity.DEBUG)
        val client = HttpClient(MockEngine {
            throw IllegalStateException("private\nmore private details", Exception("secret"))
        }) {
            installHttpLogging(tag = "TestHttp")
        }

        val failure = assertFailsWith<IllegalStateException> { client.get("https://example.com/oauth2/token?code=secret") }

        assertEquals("private\nmore private details", failure.message)
        assertEquals(
            listOf(
                MobileSyncLogSeverity.INFO to "--> GET /oauth2/token",
                MobileSyncLogSeverity.WARN to "<-- HTTP FAILED GET /oauth2/token: IllegalStateException"
            ),
            entries
        )
    }

    @Test
    fun `concurrent failed calls each name their own request`() = runTest {
        configure(MobileSyncLogSeverity.DEBUG)
        val started = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine { request ->
            if (request.method == HttpMethod.Get) started.await() else started.complete(Unit)
            throw IllegalStateException("offline ${request.url}")
        }) {
            installHttpLogging(tag = "TestHttp")
        }

        val first = launch { assertFailsWith<IllegalStateException> { client.get("https://example.com/v1/sync?token=secret") } }
        val second = launch { assertFailsWith<IllegalStateException> { client.post("https://example.com/oauth2/revoke") } }
        first.join()
        second.join()

        assertEquals(
            setOf(
                "<-- HTTP FAILED GET /v1/sync: IllegalStateException",
                "<-- HTTP FAILED POST /oauth2/revoke: IllegalStateException"
            ),
            entries.filter { it.first == MobileSyncLogSeverity.WARN }.map { it.second }.toSet()
        )
    }

    @Test
    fun `timeout logs a warning with no url or cause details`() = runTest {
        configure(MobileSyncLogSeverity.INFO)
        val client = HttpClient(MockEngine { awaitCancellation() }) {
            install(HttpTimeout) { requestTimeoutMillis = 50 }
            installHttpLogging(tag = "TestHttp")
        }

        assertFailsWith<HttpRequestTimeoutException> { client.post("https://example.com/v1/sync?secret") }

        assertEquals(MobileSyncLogSeverity.WARN to "<-- HTTP FAILED POST /v1/sync: HttpRequestTimeoutException", entries.last())
    }

    @Test
    fun `cancelled call logs at info without the cancellation message`() = runTest {
        configure(MobileSyncLogSeverity.INFO)
        val started = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine {
            started.complete(Unit)
            awaitCancellation()
        }) {
            installHttpLogging(tag = "TestHttp")
        }

        val call = launch { client.get("https://example.com/v1/sync?secret") }
        started.await()
        call.cancelAndJoin()

        val (severity, message) = entries.last()
        assertEquals(MobileSyncLogSeverity.INFO, severity)
        assertTrue(message.startsWith("<-- HTTP FAILED GET /v1/sync: ") && message.endsWith("CancellationException"), message)
    }
}
