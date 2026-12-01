package com.quran.shared.pipeline.integration.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** The fake server's own contract with the backend, checked over raw HTTP. */
class FakeSyncServerTest {
    private val server = FakeSyncServer()
    private val http = HttpClient.newHttpClient()
    private val token = server.issueToken(ALICE, "raw")

    @AfterTest
    fun tearDown() = server.close()

    @Test
    fun `htmlStrip drops tags, keeps their text, escapes and trims like sanitize-html`() {
        assertEquals("bold text", htmlStrip("<b>bold</b> text"))
        // An unescaped "<Tafsir>" typed on the web is a tag; the apps escape text before sending it.
        assertEquals("Q&amp;A", htmlStrip("Q&A <Tafsir>"))
        assertEquals("Q&amp;A &lt;Tafsir&gt;", htmlStrip("Q&amp;A &lt;Tafsir&gt;"))
        assertEquals("x &lt; y and \"q\"", htmlStrip("  x < y and \"q\"\n"))
        assertEquals("a", htmlStrip("a<script>alert(1)</script>"))
        assertEquals("x", htmlStrip("x<y"))
        assertNull(htmlStrip("<br/>  "))
    }

    @Test
    fun `note bodies are trimmed, length-checked as plain text, then lodash-escaped once`() {
        assertEquals("&lt;b&gt;bold&lt;/b&gt; &amp; &quot;q&quot; it&#39;s &amp;lt;", noteInputBody("\n <b>bold</b> & \"q\" it's &lt; "))
        assertEquals(10_004, noteInputBody("a".repeat(9_999) + "&").length, "10,000 before encoding")
        assertEquals("\"body\" length must be at least 6 characters long", runCatching { noteInputBody(" <><> ") }.exceptionOrNull()?.message)
        assertEquals(
            "\"body\" length must be less than or equal to 10000 characters long",
            runCatching { noteInputBody("a".repeat(10_000) + "&") }.exceptionOrNull()?.message
        )
        assertEquals("&lt; \"hi\" 'x' &apos; &#34;", lodashUnescape("&amp;lt; &quot;hi&quot; &#39;x&#39; &apos; &#34;"))
    }

    @Test
    fun `body validation runs before the head check`() {
        val stale = post(lastMutationAt = 1, mutation("NOTE", "UPDATE", resourceId = "n1", data = """{"body":"Edited text","ranges":["2:255-2:255"]}"""))

        assertEquals(422, stale.statusCode())
        val error = errorOf(stale)
        assertEquals("ValidationError", error.str("code"))
        assertEquals("\"ranges\" is not allowed", error.str("message"))
    }

    @Test
    fun `errors use the API gateway envelope and add mutationIndex only when it is on`() {
        val head = server.head(ALICE)
        val bad = mutation("COLLECTION", "CREATE", data = """{"name":"<br>"}""")
        val good = mutation("COLLECTION", "CREATE", data = """{"name":"Study"}""")

        val production = Json.parseToJsonElement(post(head, good, bad).body()).jsonObject
        assertEquals(setOf("message", "type", "success", "requestId", "details"), production.keys)
        assertEquals("unprocessable_entity", production.str("type"))
        assertEquals(JsonObject(emptyMap()), production["details"]!!.jsonObject["error"]!!.jsonObject["details"])

        server.faults.mutationIndex = true
        val be1 = errorOf(post(head, good, bad))
        assertEquals(1L, be1["details"]!!.jsonObject["mutationIndex"]!!.jsonPrimitive.long)
    }

    @Test
    fun `a note range naming a missing verse is a 500 that reports its mutation when mutationIndex is on`() {
        server.faults.mutationIndex = true

        val response = post(server.head(ALICE), mutation("NOTE", "CREATE", data = NOTE), mutation("NOTE", "CREATE", data = MISSING_VERSE))

        assertEquals(500, response.statusCode())
        val error = errorOf(response)
        assertEquals("ServerError", error.str("code"))
        assertEquals(1L, error["details"]!!.jsonObject["mutationIndex"]!!.jsonPrimitive.long)
        assertEquals(0, server.state(ALICE).notes.size)
    }

    @Test
    fun `typed errors always carry details and the bare backend envelope can replace the gateway one`() {
        server.errorEnvelope = ErrorEnvelope.BACKEND

        val response = post(server.head(ALICE), mutation("NOTE", "DELETE", resourceId = "missing"))

        assertEquals(404, response.statusCode())
        val body = Json.parseToJsonElement(response.body()).jsonObject
        assertEquals(setOf("success", "error"), body.keys)
        assertEquals(JsonObject(emptyMap()), body["error"]!!.jsonObject["details"])
    }

    @Test
    fun `a bookmark body with only mushafId falls back to the default group like the backend`() {
        post(server.head(ALICE), mutation("BOOKMARK", "CREATE", data = """{"type":"page","key":300,"mushafId":7}"""))
        post(server.head(ALICE), mutation("BOOKMARK", "CREATE", data = """{"type":"page","key":301,"mushaf":7}"""))

        val groups = server.state(ALICE).bookmarks.associate { it.key to it.group }
        assertEquals(mapOf(300 to "pages_604", 301 to "pages_548"), groups)
    }

    @Test
    fun `a reading bookmark page must fit in its mushaf's group and GET renders the group with its stand-in mushaf`() {
        val head = server.head(ALICE)
        val slot = """"slot":1,"type":"page","clientUpdatedAt":"2026-01-01T00:00:00.000Z""""

        assertEquals(422, post(head, mutation("READING_BOOKMARK", "CREATE", data = """{$slot,"key":549,"mushafId":7}""")).statusCode())
        assertEquals(422, post(head, mutation("READING_BOOKMARK", "CREATE", data = """{$slot,"key":605,"mushafId":1}""")).statusCode())
        assertEquals(200, post(head, mutation("READING_BOOKMARK", "CREATE", data = """{$slot,"key":610,"mushafId":6}""")).statusCode())

        val entry = get(since = 0).single { it.str("resource") == "READING_BOOKMARK" }["data"]!!.jsonObject
        assertEquals(listOf("pages_610", "6", "610"), listOf(entry.str("group"), entry.str("mushafId"), entry.str("key")))
    }

    @Test
    fun `with keepsMushafId GET renders a reading bookmark's written mushaf`() {
        server.account(ALICE).keepsMushafId = true
        val data = """{"slot":1,"type":"page","key":584,"mushafId":2,"clientUpdatedAt":"2026-01-01T00:00:00.000Z"}"""

        assertEquals(200, post(server.head(ALICE), mutation("READING_BOOKMARK", "CREATE", data = data)).statusCode())

        val entry = get(since = 0).single { it.str("resource") == "READING_BOOKMARK" }["data"]!!.jsonObject
        assertEquals(listOf("pages_604", "2"), listOf(entry.str("group"), entry.str("mushafId")))
    }

    @Test
    fun `an exception that models no backend behavior is recorded as a fake bug`() {
        server.faults.beforePost { error("broken test callback") }

        val response = post(server.head(ALICE), mutation("NOTE", "CREATE", data = NOTE))

        assertEquals(500, response.statusCode())
        assertEquals(1, server.internalErrors.size)
    }

    @Test
    fun `a duplicate collection name is a 409 UniqueViolationError marked DUPLICATE and rolls back the batch`() {
        server.web(ALICE).createCollection("Study")
        val head = server.head(ALICE)

        val response = post(head, mutation("NOTE", "CREATE", data = NOTE), mutation("COLLECTION", "CREATE", data = """{"name":" study "}"""))

        assertEquals(409, response.statusCode())
        val error = errorOf(response)
        assertEquals("UniqueViolationError", error.str("code"))
        assertEquals("DUPLICATE", error["details"]!!.jsonObject.str("name"))
        assertEquals(0, server.state(ALICE).notes.size)
        assertEquals(head, server.head(ALICE))
    }

    @Test
    fun `POST echoes the validated request while GET returns the stored row`() {
        val response = post(server.head(ALICE), mutation("NOTE", "CREATE", data = """{"body":"  <i>Patience</i> & light  ","ranges":["2:153-2:153"]}"""))
        val echo = Json.parseToJsonElement(response.body()).jsonObject["data"]!!.jsonObject["mutations"]!!.jsonArray.single().jsonObject

        assertEquals("&lt;i&gt;Patience&lt;/i&gt; &amp; light", echo["data"]!!.jsonObject.str("body"))
        assertEquals("false", echo["data"]!!.jsonObject["saveToQR"].toString())
        val entry = get(since = 0).single { it.str("resource") == "NOTE" }
        assertEquals("&lt;i&gt;Patience&lt;/i&gt; &amp; light", entry["data"]!!.jsonObject.str("body"))
        assertEquals(echo.str("resourceId"), entry.str("resourceId"))
    }

    @Test
    fun `the virtual Favorites entry takes a slot on page 1 and shifts later pages`() {
        repeat(5) { server.web(ALICE).addReadingSession(1, it + 1) }

        val page1 = get(since = 0, page = 1, limit = 3)
        val page2 = get(since = 0, page = 2, limit = 3, lastMutationAt = server.head(ALICE))

        assertEquals("__default__", page1.first().str("resourceId"))
        assertEquals(3, page1.size)
        assertEquals(3, page2.size)
        assertEquals(5, (page1 + page2).count { it.str("resource") == "READING_SESSION" })
        assertFalse((page1 + page2).groupBy { it.str("resourceId") }.any { it.value.size > 1 })
    }

    @Test
    fun `a page after the first without lastMutationAt is a 409 OutOfSyncError`() {
        repeat(3) { server.web(ALICE).addReadingSession(1, it + 1) }

        val response = getResponse(since = 0, page = 2, limit = 2)

        assertEquals(409, response.statusCode(), response.body())
        val body = Json.parseToJsonElement(response.body()).jsonObject
        assertEquals("Client is out of sync", body.str("message"))
        val error = errorOf(response)
        assertEquals("OutOfSyncError", error.str("code"))
        assertEquals("Client is out of sync", error.str("message"))
        assertEquals(JsonObject(emptyMap()), error["details"])
    }

    @Test
    fun `a page after the first with a stale lastMutationAt is a 409 OutOfSyncError`() {
        repeat(3) { server.web(ALICE).addReadingSession(1, it + 1) }
        val page1Head = server.head(ALICE)
        server.clock.advanceBy(1_000)
        server.web(ALICE).addReadingSession(2, 1)
        assertNotEquals(page1Head, server.head(ALICE))

        val response = getResponse(since = 0, page = 2, limit = 2, lastMutationAt = page1Head)

        assertEquals(409, response.statusCode(), response.body())
        assertEquals("OutOfSyncError", errorOf(response).str("code"))
    }

    /** The guard runs after the between-pages write lands, so page 1's head is stale by then. */
    @Test
    fun `a write between pages makes page 1's head stale for page 2`() {
        repeat(3) { server.web(ALICE).addReadingSession(1, it + 1) }
        server.faults.betweenPages {
            server.clock.advanceBy(1_000)
            server.web(ALICE).addReadingSession(2, 1)
        }
        val page1 = getResponse(since = 0, page = 1, limit = 2)
        val page1Head = Json.parseToJsonElement(page1.body()).jsonObject["data"]!!.jsonObject["lastMutationAt"]!!.jsonPrimitive.long

        val response = getResponse(since = 0, page = 2, limit = 2, lastMutationAt = page1Head)

        assertEquals(409, response.statusCode(), response.body())
        assertEquals("OutOfSyncError", errorOf(response).str("code"))
        assertNotEquals(page1Head, server.head(ALICE), "the write landed")
    }

    @Test
    fun `a page after the first with page 1's head is served`() {
        repeat(3) { server.web(ALICE).addReadingSession(1, it + 1) }
        val page1 = getResponse(since = 0, page = 1, limit = 2)
        val page1Head = Json.parseToJsonElement(page1.body()).jsonObject["data"]!!.jsonObject["lastMutationAt"]!!.jsonPrimitive.long

        val page2 = get(since = 0, page = 2, limit = 2, lastMutationAt = page1Head)

        assertEquals(2, page2.size)
    }

    @Test
    fun `page 1 never needs lastMutationAt`() {
        repeat(3) { server.web(ALICE).addReadingSession(1, it + 1) }

        assertEquals(200, getResponse(since = 0, page = 1, limit = 2).statusCode())
        assertEquals(200, getResponse(since = 0, page = 1, limit = 2, lastMutationAt = 1).statusCode(), "a stale head on page 1 is ignored")
    }

    @Test
    fun `GET validates lastMutationAt as a non-negative integer`() {
        mapOf(
            "-1" to "\"lastMutationAt\" must be greater than or equal to 0",
            "1.5" to "\"lastMutationAt\" must be an integer",
            "soon" to "\"lastMutationAt\" must be a number"
        ).forEach { (value, message) ->
            val response = getResponse(since = 0, page = 1, limit = 2, lastMutationAt = value)
            assertEquals(422, response.statusCode(), value)
            assertEquals("ValidationError", errorOf(response).str("code"))
            assertEquals(message, errorOf(response).str("message"))
        }
    }

    @Test
    fun `removing a verse from Favorites deletes a bookmark in no other collection`() {
        server.web(ALICE).addBookmark(2, 255)
        val bookmarkId = server.state(ALICE).bookmarkAt(2, 255)!!.id

        val response = post(server.head(ALICE), mutation("COLLECTION_BOOKMARK", "DELETE", data = """{"collectionId":"__default__","bookmarkId":"$bookmarkId"}"""))

        assertEquals(200, response.statusCode())
        val echo = Json.parseToJsonElement(response.body()).jsonObject["data"]!!.jsonObject["mutations"]!!.jsonArray.single().jsonObject
        assertNull(echo["resourceId"])
        assertNull(server.state(ALICE).bookmarkAt(2, 255))
        val deletes = get(since = 0).filter { it.str("type") == "DELETE" }.map { it.str("resource") }
        assertEquals(listOf("BOOKMARK", "COLLECTION_BOOKMARK"), deletes)
    }

    @Test
    fun `a legacy Favorites bookmark is logged only as a BOOKMARK carrying the flag`() {
        server.faults.legacyFavorites = true
        server.web(ALICE).addBookmark(2, 255)

        val entries = get(since = 0).filter { it.str("resourceId") != "__default__" }

        assertEquals(listOf("BOOKMARK"), entries.map { it.str("resource") })
        assertEquals("true", entries.single()["data"]!!.jsonObject.str("isInDefaultCollection"))
    }

    @Test
    fun `the profile's avatars are built as avatarsBuilder builds them`() {
        fun avatarsFor(photoUrl: String?): Map<String, String> {
            server.web(ALICE).editProfile(firstName = "Alice", photoUrl = photoUrl)
            val response = http.send(
                HttpRequest.newBuilder(URI("${server.url}/v1/users/profile")).header("x-auth-token", token).GET().build(),
                HttpResponse.BodyHandlers.ofString()
            )
            assertEquals(200, response.statusCode(), response.body())
            val avatars = Json.parseToJsonElement(response.body()).jsonObject["data"]!!.jsonObject["avatars"]!!.jsonObject
            return avatars.mapValues { it.value.jsonPrimitive.content }
        }

        assertEquals(
            listOf("small", "medium", "large").associateWith { "$AVATARS_HOST/events/banner/en/avatars/alice/$it.png?v=7" },
            avatarsFor(".png.7")
        )
        assertEquals(
            "$AVATARS_HOST/events/banner/en/avatars/folder/medium.png?v=0",
            avatarsFor("folder")["medium"],
            "a file name names the folder; the extension and version default"
        )
        assertEquals(mapOf("small" to "", "medium" to "", "large" to ""), avatarsFor(null))
    }

    private fun mutation(resource: String, type: String, resourceId: String? = null, data: String? = null) = buildString {
        append("""{"resource":"$resource","type":"$type"""")
        resourceId?.let { append(""","resourceId":"$it"""") }
        data?.let { append(""","data":$it""") }
        append("}")
    }

    private fun post(lastMutationAt: Long, vararg mutations: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("${server.url}/v1/sync?lastMutationAt=$lastMutationAt"))
            .header("x-auth-token", token)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"mutations":[${mutations.joinToString(",")}]}"""))
            .build(),
        HttpResponse.BodyHandlers.ofString()
    )

    private fun getResponse(since: Long, page: Int = 1, limit: Int = 1000, lastMutationAt: Any? = null): HttpResponse<String> {
        val continuation = lastMutationAt?.let { "&lastMutationAt=$it" }.orEmpty()
        return http.send(
            HttpRequest.newBuilder(URI("${server.url}/v1/sync?mutationsSince=$since&page=$page&limit=$limit$continuation"))
                .header("x-auth-token", token).GET().build(),
            HttpResponse.BodyHandlers.ofString()
        )
    }

    private fun get(since: Long, page: Int = 1, limit: Int = 1000, lastMutationAt: Long? = null): List<JsonObject> {
        val response = getResponse(since, page, limit, lastMutationAt)
        assertEquals(200, response.statusCode(), response.body())
        val data = Json.parseToJsonElement(response.body()).jsonObject["data"]!!.jsonObject
        return (data["mutations"] as JsonArray).map { it.jsonObject }
    }

    /** The backend's `error` inside the gateway envelope. */
    private fun errorOf(response: HttpResponse<String>): JsonObject =
        Json.parseToJsonElement(response.body()).jsonObject["details"]!!.jsonObject["error"]!!.jsonObject

    private fun JsonObject.str(key: String): String? = text(key)

    private companion object {
        const val ALICE = "alice"
        const val NOTE = """{"body":"A valid note body","ranges":["1:1-1:7"]}"""
        const val MISSING_VERSE = """{"body":"A note on 2:300","ranges":["2:300-2:300"]}"""
    }
}
