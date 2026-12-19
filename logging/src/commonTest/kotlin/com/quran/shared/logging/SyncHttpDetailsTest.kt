package com.quran.shared.logging

import com.quran.shared.logging.MobileSyncLogDetail.FULL
import com.quran.shared.logging.MobileSyncLogDetail.SAFE
import com.quran.shared.logging.MobileSyncLogSeverity.DEBUG
import com.quran.shared.logging.MobileSyncLogSeverity.INFO
import com.quran.shared.logging.MobileSyncLogSeverity.VERBOSE
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.client.utils.HttpRequestIsReadyForSending
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncHttpDetailsTest {
    private val entries = mutableListOf<String>()
    private val sink = MobileSyncLogSink { severity, tag, message -> entries += "$severity $tag $message" }

    private fun syncClient(baseUrl: String = "https://example.org", handler: MockRequestHandler) =
        HttpClient(MockEngine(handler)) { installHttpLogging("SyncHttp", syncBaseUrl = baseUrl) }

    @AfterTest
    fun reset() {
        MobileSyncLogging.configure({ _, _, _ -> }, VERBOSE)
    }

    @Test
    fun `only full debug includes sync fields and neither mode exposes auth fields or alters the wire data`() = runTest {
        val mutations = """[{"resource":"NOTE","resourceId":"note-id","type":"CREATE","data":{
            "body":"note text password=example https://example.org","ranges":["2:255"],
            "refreshToken":"secret-refresh","password":"secret-password"}},
            {"resource":"COLLECTION","data":{"name":"echo secret-access","metadata":{"source":"ios","access_token":"secret-nested"}}},
            {"resource":"COLLECTION","data":{"name":"echo secret-cookie"}},
            {"resource":"COLLECTION","data":{"name":"echo secret-url"}},
            {"resource":"NOTE","data":{"body":"echo secret-access"}},
            {"resource":"COLLECTION","data":{"name":"echo secret-key"}},
            {"resource":"COLLECTION","data":{"name":"echo secret-basic"}}]"""
        val sent = """{"mutations":$mutations,"id_token":"secret-id"}"""
        val echoed = mutations.replace("secret-cookie", "secret-new-cookie")
        val received = """{"data":{"mutations":$echoed,"lastMutationAt":20,"accessToken":"secret-new"}}"""
        val client = HttpClient(MockEngine { request ->
            assertEquals(sent, (request.body as TextContent).text)
            assertEquals("secret-access", request.headers["x-auth-token"])
            respond(received, HttpStatusCode(200, "secret-status"), headersOf(
                HttpHeaders.ContentType to listOf("application/json; private=secret-param"),
                HttpHeaders.SetCookie to listOf("session=secret-new-cookie; Secure"),
                HttpHeaders.Location to listOf("https://example.com/?code=secret-redirect"),
                "X-Token" to listOf("secret-response")
            ))
        }) {
            installHttpLogging("SyncHttp", syncBaseUrl = "https://example.org/secret-prefix")
            defaultRequest { header("X-Client-Version", "build-42") }
        }

        for (detail in listOf(SAFE, FULL)) {
            for (level in listOf(VERBOSE, DEBUG, INFO)) {
                entries.clear()
                MobileSyncLogging.configure(sink, level, detail)
                val url = "https://example.org/secret-prefix/v1/sync?lastMutationAt=12&code=secret-url&page=secret-page#secret-fragment"
                val response = client.post(url) {
                    header(HttpHeaders.Authorization, "Basic secret-basic")
                    header(HttpHeaders.Cookie, "other=value; session=secret-cookie")
                    header("X-Auth-Token", "secret-access")
                    header("x-client-id", "secret-client")
                    header("X-Api-Key", "secret-key")
                    contentType(ContentType.Application.Json)
                    setBody(sent)
                }
                val text = response.bodyAsText()
                assertEquals(received, text)
                assertFalse(entries.any { "secret-" in it }, entries.toString())
                val details = entries.filter { it.startsWith("DEBUG ") }
                if (detail == FULL && level != INFO) {
                    assertEquals(2, details.size)
                    assertTrue("X-Client-Version=build-42" in details.first())
                    assertTrue(details.all { "lastMutationAt=12" in it && "Content-Type=application/json" in it })
                    assertTrue(details.all { "note text password=example https://example.org" in it })
                    assertTrue(details.all { "2:255" in it && "note-id" in it && "ios" in it })
                    assertTrue(details.last().contains("lastMutationAt\":20"))
                } else {
                    assertEquals(emptyList(), details)
                    assertFalse(entries.any { "note text" in it || "lastMutationAt" in it || "build-42" in it })
                }
            }
        }
    }

    @Test
    fun `large sync responses log the page once and every complete note in order in bounded batches`() = runTest {
        val notes = List(41) { "$it-" + "نa".repeat(4_620) }
        val mutations = notes.joinToString(",") { note ->
            """{"resource":"NOTE","data":{"body":"$note","color":"blue","refreshToken":"unreviewed"}}"""
        }
        val text = """{"data":{"lastMutationAt":42,"hasMore":true,"mutations":[$mutations]}}"""
        val client = syncClient { respond(text) }
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        assertEquals(text, client.get("https://example.org/v1/sync?page=2").bodyAsText())

        val lines = entries.filter { "DEBUG SyncHttp <--" in it }
        assertEquals(4, lines.size)
        assertTrue(lines.all { "page=2" in it && "unreviewed" !in it })
        assertTrue(lines.first().endsWith("""{"data":{"lastMutationAt":42,"hasMore":true}}"""))
        val batches = lines.drop(1).map { Json.parseToJsonElement(it.substring(it.indexOf('['))).jsonArray }
        assertEquals(listOf(20, 20, 1), batches.map { it.size })
        assertTrue(batches.flatten().all { it.jsonObject.getValue("data").jsonObject["color"]?.jsonPrimitive?.content == "blue" })
        assertEquals(notes, batches.flatten().map {
            it.jsonObject.getValue("data").jsonObject.getValue("body").jsonPrimitive.content
        })
    }

    @Test
    fun `full preserves unexpected sync shapes and new fields while filtering nested credentials`() = runTest {
        val text = """{"data":{"mutations":[
            {"resource":"NEW_THING","data":{"newField":[{"nested":true,"client_secret":"secret-value"}],"color":"red"}},
            {"resource":"NOTE","data":{"body":123,"ranges":[{"start":2},false,null],"key":"new-key"}},
            42,null
        ],"future":true}}"""
        val client = syncClient { respond(text) }
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        client.get("https://example.org/v1/sync")

        val line = entries.last()
        assertEquals(
            Json.parseToJsonElement(text.replace("secret-value", "[redacted]")),
            Json.parseToJsonElement(line.substring(line.indexOf('{')))
        )
    }

    @Test
    fun `short cookies leave note text and sync fields intact while opaque cookies stay private`() = runTest {
        val text = """{"data":{"mutations":[{"resource":"NOTE","data":{"body":"When a note is sent"}}],
            "lastMutationAt":1,"hasMore":true,"echo":"echo private-cookie"}}"""
        val client = syncClient {
            respond(text, HttpStatusCode.OK, headersOf(
                HttpHeaders.SetCookie to listOf("lang=en; Path=/", "ab_group=a", "session=private-cookie; Secure")
            ))
        }
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        client.get("https://example.org/v1/sync") {
            header(HttpHeaders.Cookie, "region=us; experiment=t")
        }
        client.close()

        assertFalse(entries.any { "cookie" in it.lowercase() })
        val line = entries.last()
        val payload = line.substring(line.indexOf('{'))
        assertEquals(Json.parseToJsonElement(text.replace("echo private-cookie", "[redacted]")), Json.parseToJsonElement(payload))
    }

    @Test
    fun `short or response only credential headers leave booleans and note text intact`() = runTest {
        val text = """{"success":true,"data":{"mutations":[
            {"resource":"NOTE","data":{"body":"that is untrue","saveToQR":true}},
            {"resource":"COLLECTION","data":{"name":"one","isPrivate":true}}],"lastMutationAt":1,"hasMore":false}}"""
        val client = syncClient {
            respond(text, HttpStatusCode.OK, headersOf(HttpHeaders.AccessControlAllowCredentials to listOf("true")))
        }
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        client.get("https://example.org/v1/sync") { header("X-Api-Key", "one") }
        client.close()

        val line = entries.last()
        assertEquals(Json.parseToJsonElement(text), Json.parseToJsonElement(line.substring(line.indexOf('{'))))
    }

    @Test
    fun `masking multiple credential bearing keys preserves every JSON member`() {
        val redaction = DiagnosticRedaction(null, headersOf("x-auth-token", "private-token"))
        val body = Json.parseToJsonElement(
            """{"private-token-first":1,"private-token-second":2,"[redacted]":3,"[redacted]#1":4}"""
        )
        val filtered = redaction.sync(body).jsonObject
        assertFalse(filtered.keys.any { "private-token" in it })
        assertEquals(listOf("1", "2", "3", "4"), filtered.values.map { it.jsonPrimitive.content })
        assertEquals("3", filtered.getValue("[redacted]").jsonPrimitive.content)
        assertEquals("4", filtered.getValue("[redacted]#1").jsonPrimitive.content)
    }

    @Test
    fun `only full records server errors gateway IDs and diagnostic headers`() = runTest {
        val text = """{"requestId":"gateway-1","details":{"error":{"code":"FutureCode","message":"bad range",
            "details":{"mutationIndex":0,"more":[{"apiKey":"secret-1"}],"echo":"secret-2"}}}}"""
        val client = syncClient {
            respond(text, HttpStatusCode(422, "secret-status"), headersOf(
                "x-amzn-requestid" to listOf("aws-123"),
                "x-request-id" to listOf("proxy-456"),
                "Retry-After" to listOf("45"),
                "X-Mutation-At" to listOf("1389"),
                "Location" to listOf("/return?session=secret-id"),
                "Link" to listOf("</v1/sync?key=secret-cursor>; rel=\"next\""),
                "Content-Location" to listOf("/v1/sync"),
                "X-Future" to listOf("value-1", "value-2"),
                "X-Echo" to listOf("echo secret-2"),
                "X-Session-Token" to listOf("secret-header"),
                "www-authenticate" to listOf("Negotiate secret-challenge"),
                "Proxy-Authenticate" to listOf("Digest realm=\"proxy\", nonce=\"secret-nonce\", opaque=\"secret-opaque\""),
                "Set-Cookie" to listOf("auth=secret-cookie"),
                "X-Trace" to listOf("echo secret-cookie")
            ))
        }
        for (detail in MobileSyncLogDetail.entries) {
            entries.clear()
            MobileSyncLogging.configure(sink, DEBUG, detail)
            client.get("https://example.org/v1/sync") {
                header("x-auth-token", "secret-2")
                header("X-Device-Platform", "test-ios")
                header("Referer", "/return?next=secret-path")
                header("X-Api-Key", "secret-key")
                header("X-Forwarded-Authorization", "secret-forwarded")
                header("Cookie", "session=secret-session")
                header("X-Request-Trace", "echo secret-session")
            }
            val log = entries.joinToString()
            assertFalse("secret" in log, log)
            for (field in listOf(
                "aws-123", "proxy-456", "Retry-After=45", "gateway-1", "bad range", "FutureCode", "mutationIndex",
                "X-Mutation-At=1389", "X-Future=value-1", "X-Future=value-2", "X-Device-Platform=test-ios",
                "Location=[redacted]", "Link=[redacted]", "Content-Location=/v1/sync", "Referer=[redacted]"
            )) {
                assertEquals(detail == FULL, field in log, log)
            }
            assertFalse(listOf(
                "x-auth-token", "X-Api-Key", "Cookie", "X-Session-Token", "Authorization",
                HttpHeaders.WWWAuthenticate, HttpHeaders.ProxyAuthenticate
            ).any {
                log.contains(it, ignoreCase = true)
            }, log)
        }
    }

    @Test
    fun `full filters unquoted sync and profile values without changing safe JSON types`() = runTest {
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        suspend fun record(body: String, profile: Boolean = false): String {
            entries.clear()
            val route = if (profile) "users/profile" else "sync"
            val client = syncClient { respond(body, if (profile) HttpStatusCode.OK else HttpStatusCode.Unauthorized) }
            client.get("https://example.org/v1/$route") {
                header("x-auth-token", "private-token")
            }
            client.close()
            assertFalse(entries.any { "private-" in it })
            return entries.single { "DEBUG SyncHttp <--" in it }
        }

        assertTrue("[redacted]" in record("private-token"))
        assertTrue("[redacted]" in record("access_token=private-opaque"))
        assertTrue("""["[redacted]",42,true,null]""" in record("""{"data":[private-token,42,true,null]}"""))
        val preview = record("start" + "x".repeat(65_536) + "tail")
        assertTrue("start" in preview && "truncated" in preview && "tail" in preview)
        val profile = record(
            """{"success":private-token,"data":{"id":private-token,"firstName":access_token=private-value,"lastName":"Name"}}""",
            profile = true
        )
        assertTrue("Name" in profile && "[redacted]" in profile)
    }

    @Test
    fun `invalid JSON includes a bounded filtered preview only in full`() = runTest {
        val html = """<html><a href="https://example.org">Bad gateway</a>""" + "x".repeat(4_096) + "tail"
        val large = "<html>Bad gateway" + "ن".repeat(20_000) + "omitted" + "😀".repeat(10_000) + "tail"
        // Include whitespace so the parser cannot accept the whole page as one unquoted primitive.
        val overlapping = "<html> ".padEnd(32_768 - "private-toke".length, 'x') + "private-token" + "x".repeat(50_000)
        val tailSize = 32_768 - " ...[truncated]... ".length
        val overlappingTail = "<html> " + "x".repeat(50_000) + "private-token" + "y".repeat(tailSize - 5)
        for (body in listOf(
            html, large, overlapping, overlappingTail, "echo private-token", """{"access_token":"private-value""",
            """{"id_token_hint":"private-value""", """{"message":"{\"password\":\"private-value\"}"""
        )) {
            val client = syncClient {
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html; charset=utf-8"))
            }
            for (detail in MobileSyncLogDetail.entries) {
                entries.clear()
                MobileSyncLogging.configure(sink, DEBUG, detail)
                client.get("https://example.org/v1/sync") {
                    header("x-auth-token", "private-token")
                }
                val log = entries.joinToString()
                assertEquals(detail == FULL, "Content-Type=text/html" in log)
                assertFalse("private-" in log)
                if (detail == FULL) {
                    val preview = Json.parseToJsonElement(log.substringAfter("preview=")).jsonPrimitive.content
                    when (body) {
                        html -> assertEquals(html, preview)
                        large -> {
                            assertTrue(preview.startsWith("<html>Bad gateway") && preview.endsWith("tail"))
                            assertTrue("truncated" in preview && "omitted" !in preview)
                            assertFalse('\uFFFD' in preview)
                            assertTrue(preview.encodeToByteArray().size in 65_528..65_536)
                        }
                        else -> assertEquals("[redacted]", preview)
                    }
                } else {
                    assertFalse("preview=" in log)
                }
            }
            client.close()
        }
    }

    @Test
    fun `full leaves relative URLs to the configured host`() = runTest {
        val client = HttpClient(MockEngine { request ->
            assertEquals("https://sync.example.org/auth/v1/sync", request.url.toString())
            respond("{}")
        }) {
            installHttpLogging("SyncHttp", syncBaseUrl = "https://sync.example.org/auth")
            defaultRequest { url("https://sync.example.org") }
        }
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        client.get("/auth/v1/sync")
        assertTrue(entries.any { "--> GET https://sync.example.org:443/auth/v1/sync" in it })
        assertFalse(entries.any { "localhost" in it })
    }

    @Test
    fun `profile records known fields without credentials avatar links or arbitrary new fields`() = runTest {
        val text = """{"success":true,"data":{"id":"user-id","email":"a@example.com","fullName":"A Name",
            "avatars":{"medium":"https://example.org/image?signature=secret"},"idToken":"secret-id",
            "code":"secret-code","credentials":{"password":"secret"},"firstName":"echo secret-access"}}"""
        val client = syncClient("https://example.org/auth") { respond(text) }
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        client.get("https://example.org/auth/v1/users/profile") {
            header("x-auth-token", "secret-access")
        }
        assertTrue(entries.any { "user-id" in it && "a@example.com" in it && "A Name" in it })
        assertFalse(entries.any { "secret" in it })
    }

    @Test
    fun `an in flight response never crosses a recording boundary even when reusing the sink`() = runTest {
        val body = """{"data":{"fullName":"private name"}}"""
        val second = mutableListOf<String>()
        val otherSink = MobileSyncLogSink { level, _, message -> second += "$level $message" }
        for (start in listOf(SAFE, FULL)) {
            for (end in listOf(null, sink, otherSink)) {
                val started = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val client = syncClient {
                    started.complete(Unit)
                    finish.await()
                    respond(body)
                }
                MobileSyncLogging.configure(sink, DEBUG, start)
                val call = launch {
                    client.get("https://example.org/v1/users/profile")
                }
                started.await()
                MobileSyncLogging.configure(sink, DEBUG)
                if (end != null) MobileSyncLogging.configure(end, DEBUG, FULL)
                finish.complete(Unit)
                call.join()
                client.close()
            }
        }
        val details = entries.filter { it.startsWith("DEBUG ") }
        assertEquals(3, details.size)
        assertTrue(details.all { "--> GET" in it })
        assertFalse(second.any { it.startsWith("DEBUG ") })
        assertFalse((entries + second).any { "private name" in it })
    }

    @Test
    fun `full does not consume a streaming response or log unknown routes`() = runTest {
        val client = syncClient { respond("""{"value":"private"}""") }
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        client.prepareGet("https://example.org/v1/sync").execute { response ->
            assertEquals("""{"value":"private"}""", response.bodyAsText())
        }
        client.post("https://example.org/other") { setBody("private") }
        assertFalse(entries.any { "private" in it })
        client.close()
    }

    @Test
    fun `without a sync base full keeps sync and profile calls summary only`() = runTest {
        val client = HttpClient(MockEngine { respond("""{"data":{"fullName":"private"}}""") }) {
            installHttpLogging("SyncHttp")
        }
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        client.get("https://example.org/v1/sync")
        client.get("https://example.org/v1/users/profile")
        assertEquals(4, entries.size)
        assertTrue(entries.all { it.startsWith("INFO ") && "private" !in it })
        client.close()
    }

    @Test
    fun `full excludes requests and responses outside the configured sync base`() = runTest {
        val client = syncClient {
            respond("""{"data":{"fullName":"private response"}}""", headers = headersOf("X-Trace", "private trace"))
        }
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        val otherBases = listOf(
            "https://other.example.org", "https://example.org/contacts", "https://example.org:8443", "http://example.org"
        )
        for (base in otherBases) {
            client.post("$base/v1/sync") {
                header("X-Device", "private device")
                contentType(ContentType.Application.Json)
                setBody("""{"value":"private request"}""")
            }
            client.get("$base/v1/users/profile")
        }
        assertTrue(entries.any { "200 POST /v1/sync" in it })
        assertFalse(entries.any { it.startsWith("DEBUG ") || "private" in it }, entries.toString())
        client.close()
    }

    @Test
    fun `full skips response details when Ktor rewrites the method or destination before sending`() = runTest {
        val sync = "https://example.org/v1/sync"
        val body = """{"data":{"fullName":"private name"}}"""
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        for ((method, destination) in listOf(
            HttpMethod.Post to sync,
            HttpMethod.Get to "https://other.example.org/v1/sync",
            HttpMethod.Get to "https://example.org/v1/users/profile"
        )) {
            entries.clear()
            val client = syncClient { request ->
                assertEquals(method, request.method)
                assertEquals(destination, request.url.toString())
                respond(body, headers = headersOf("X-Trace", "private trace"))
            }
            client.monitor.subscribe(HttpRequestIsReadyForSending) { request ->
                request.method = method
                request.url(destination)
            }
            assertEquals(body, client.get(sync).bodyAsText())
            client.close()
            assertTrue(entries.any { "DEBUG SyncHttp --> GET" in it })
            assertTrue(entries.any { "INFO SyncHttp <-- 200" in it })
            assertFalse(entries.any { "DEBUG SyncHttp <--" in it || "private" in it }, entries.toString())
        }
    }

    @Test
    fun `a sync redirect keeps the status and skips the redirect body and destination details`() = runTest {
        val client = syncClient { request ->
            if (request.url.encodedPath == "/v1/sync") {
                val location = "https://example.org/v1/users/profile?session=secret-session"
                respond("<html>Go to $location</html>", HttpStatusCode.Found, headersOf(HttpHeaders.Location, location))
            } else {
                respond("""{"data":{"fullName":"secret"}}""")
            }
        }
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        val response = client.get("https://example.org/v1/sync")
        assertTrue("secret" in response.bodyAsText())
        assertTrue(entries.any { "302 GET /v1/sync" in it })
        assertTrue(entries.any { "302 GET https://example.org" in it && "Location=[redacted]" in it })
        assertTrue(entries.any { "200 GET /v1/users/profile" in it })
        assertFalse(entries.any { "secret" in it || "<html>" in it }, entries.toString())
        client.close()
    }
}
