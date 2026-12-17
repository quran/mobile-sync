package com.quran.shared.logging

import com.quran.shared.logging.MobileSyncLogDetail.FULL
import com.quran.shared.logging.MobileSyncLogDetail.SAFE
import com.quran.shared.logging.MobileSyncLogSeverity.DEBUG
import com.quran.shared.logging.MobileSyncLogSeverity.INFO
import com.quran.shared.logging.MobileSyncLogSeverity.VERBOSE
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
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
        }) { installHttpLogging("SyncHttp") }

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
                    logSyncRequest(Json.parseToJsonElement(sent).jsonObject)
                }
                val text = response.bodyAsText()
                assertEquals(received, text)
                response.logSyncResponse(Json.parseToJsonElement(text).jsonObject)
                assertFalse(entries.any { "secret-" in it }, entries.toString())
                val details = entries.filter { it.startsWith("DEBUG ") }
                if (detail == FULL && level != INFO) {
                    assertEquals(2, details.size)
                    assertTrue(details.all { "lastMutationAt=12" in it && "Content-Type=application/json" in it })
                    assertTrue(details.all { "note text password=example https://example.org" in it })
                    assertTrue(details.all { "2:255" in it && "note-id" in it && "ios" in it })
                    assertTrue(details.last().contains("lastMutationAt\":20"))
                } else {
                    assertEquals(emptyList(), details)
                    assertFalse(entries.any { "note text" in it || "lastMutationAt" in it })
                }
            }
        }
    }

    @Test
    fun `large sync responses log the page once and every complete note in order in bounded batches`() = runTest {
        val notes = List(41) { "$it-" + "نa".repeat(4_620) }
        val mutations = notes.joinToString(",") { note ->
            """{"resource":"NOTE","data":{"body":"$note","key":"unreviewed"}}"""
        }
        val text = """{"data":{"lastMutationAt":42,"hasMore":true,"mutations":[$mutations]}}"""
        val client = HttpClient(MockEngine { respond(text) })
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        val response = client.get("https://example.org/v1/sync?page=2") { logSyncRequest() }
        response.logSyncResponse(Json.parseToJsonElement(response.bodyAsText()).jsonObject)

        val lines = entries.filter { "<--" in it }
        assertEquals(4, lines.size)
        assertTrue(lines.all { "page=2" in it && "unreviewed" !in it })
        assertTrue(lines.first().endsWith("""{"data":{"lastMutationAt":42,"hasMore":true}}"""))
        val batches = lines.drop(1).map { Json.parseToJsonElement(it.substring(it.indexOf('['))).jsonArray }
        assertEquals(listOf(20, 20, 1), batches.map { it.size })
        assertEquals(notes, batches.flatten().map {
            it.jsonObject.getValue("data").jsonObject.getValue("body").jsonPrimitive.content
        })
    }

    @Test
    fun `full logs only the fields belonging to each resource and omits data for unknown resources`() = runTest {
        val text = """{"data":{"mutations":[
            {"resource":"NEW","data":{"key":"unexpected","body":"unexpected","clientCreatedAt":"unexpected"}},
            {"resource":"NOTE","data":{"body":"a &quot;note&quot;","key":"unexpected","metadata":{"source":"unexpected"}}},
            {"resource":"COLLECTION","data":{"name":"Study","body":"unexpected"}},
            {"resource":"COLLECTION_BOOKMARK","data":{"collectionId":"study-id","bookmarkId":"verse-id","name":"unexpected"}},
            {"resource":"BOOKMARK","data":{"bookmarkType":"ayah","key":2,"ranges":["unexpected"]}},
            {"resource":"READING_SESSION","data":{"chapterNumber":18,"verseNumber":1,"slot":"unexpected"}},
            {"resource":"READING_BOOKMARK","data":{"slot":3,"mushafId":7,"bookmarkId":"unexpected"}}
        ]}}"""
        val client = HttpClient(MockEngine { respond(text) })
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        val response = client.get("https://example.org/v1/sync") { logSyncRequest() }
        response.logSyncResponse(Json.parseToJsonElement(response.bodyAsText()).jsonObject)

        val log = entries.last()
        assertFalse("unexpected" in log, log)
        assertTrue("""{"resource":"NEW"}""" in log, log)
        for (field in listOf("a &quot;note&quot;", "Study", "study-id", "verse-id", "ayah", "chapterNumber", "slot", "mushafId")) {
            assertTrue(field in log, log)
        }
    }

    @Test
    fun `a failed response never logs an unknown code or body in either mode`() = runTest {
        val client = HttpClient(MockEngine {
            respond("secret-error", HttpStatusCode(401, "secret-status"), headersOf("Retry-After", "45"))
        }) { installHttpLogging("SyncHttp") }
        for (detail in MobileSyncLogDetail.entries) {
            MobileSyncLogging.configure(sink, DEBUG, detail)
            val response = client.get("https://example.org/v1/sync") { logSyncRequest() }
            assertEquals("secret-error", response.bodyAsText())
            response.logSyncResponse(errorCode = "secret-code")
        }
        assertEquals(1, entries.count { "DEBUG SyncHttp <-- 401" in it && "Retry-After=45" in it })
        assertFalse(entries.any { "secret" in it })
    }

    @Test
    fun `profile records known fields without credentials avatar links or arbitrary new fields`() = runTest {
        val text = """{"success":true,"data":{"id":"user-id","email":"a@example.com","fullName":"A Name",
            "avatars":{"medium":"https://example.org/image?signature=secret"},"idToken":"secret-id",
            "code":"secret-code","credentials":{"password":"secret"},"firstName":"echo secret-access"}}"""
        val client = HttpClient(MockEngine { respond(text) })
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        val response = client.get("https://example.org/auth/v1/users/profile") {
            header("x-auth-token", "secret-access")
            logSyncRequest()
        }
        response.logSyncResponse(Json.parseToJsonElement(response.bodyAsText()).jsonObject)
        assertTrue(entries.any { "user-id" in it && "a@example.com" in it && "A Name" in it })
        assertFalse(entries.any { "secret" in it })
    }

    @Test
    fun `an in flight response never crosses a recording boundary even when reusing the sink`() = runTest {
        val body = Json.parseToJsonElement("""{"data":{"fullName":"private name"}}""").jsonObject
        val second = mutableListOf<String>()
        val otherSink = MobileSyncLogSink { _, _, message -> second += message }
        for (start in listOf(SAFE, FULL)) {
            for (end in listOf(null, sink, otherSink)) {
                val started = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val client = HttpClient(MockEngine {
                    started.complete(Unit)
                    finish.await()
                    respond(body.toString())
                })
                MobileSyncLogging.configure(sink, DEBUG, start)
                val call = launch {
                    val response = client.get("https://example.org/v1/users/profile") { logSyncRequest() }
                    response.logSyncResponse(body)
                }
                started.await()
                MobileSyncLogging.configure(sink, DEBUG)
                if (end != null) MobileSyncLogging.configure(end, DEBUG, FULL)
                finish.complete(Unit)
                call.join()
                client.close()
            }
        }
        assertEquals(3, entries.size)
        assertTrue(entries.all { "--> GET" in it })
        assertEquals(emptyList(), second)
    }

    @Test
    fun `a redirect cannot opt another endpoint into full logging`() = runTest {
        val client = HttpClient(MockEngine { request ->
            if (request.url.host == "example.org") {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://login.example.com/oauth2/auth?code=secret"))
            } else {
                respond("""{"data":{"fullName":"secret"}}""")
            }
        }) { installHttpLogging("SyncHttp") }
        MobileSyncLogging.configure(sink, DEBUG, FULL)
        val response = client.get("https://example.org/v1/users/profile") { logSyncRequest() }
        response.logSyncResponse(Json.parseToJsonElement(response.bodyAsText()).jsonObject)
        assertTrue(entries.any { "GET /oauth2/auth" in it })
        assertFalse(entries.any { "secret" in it })
    }
}
