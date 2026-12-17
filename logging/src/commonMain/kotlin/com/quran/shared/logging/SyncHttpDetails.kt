package com.quran.shared.logging

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.request
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.isSuccess
import io.ktor.util.AttributeKey
import io.ktor.util.StringValues
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.native.HiddenFromObjC

private const val PROFILE = "/v1/users/profile"
private const val SYNC = "/v1/sync"
private const val MUTATIONS_PER_RECORD = 20
private val syncParameters = listOf("mutationsSince", "page", "limit", "lastMutationAt")
private val syncErrors = setOf("UniqueViolationError", "OutOfSyncError", "ValidationError", "NotFoundError", "ForbiddenError")

private class Recording(val writer: DiagnosticLogWriter, val url: Url, val label: String, val profile: Boolean)
private val recordingKey = AttributeKey<Recording>("MobileSyncRecording")

/** Only called by the sync and profile APIs. Never inspect a raw Ktor body or an OAuth request. */
@HiddenFromObjC
fun HttpRequestBuilder.logSyncRequest(body: JsonObject? = null) {
    val writer = fullDebugWriter() ?: return
    if (url.host.isEmpty()) return // build() would set the host before Ktor's DefaultRequest resolves it.
    val target = url.build()
    val route = when {
        target.encodedPath.endsWith(SYNC) && (method == HttpMethod.Get || method == HttpMethod.Post) -> SYNC
        target.encodedPath.endsWith(PROFILE) && method == HttpMethod.Get -> PROFILE
        else -> return
    }
    val query = syncParameters.mapNotNull { key ->
        target.parameters[key]?.toLongOrNull()?.let { "$key=$it" }
    }.joinToString("&")
    val path = if (target.encodedPath == "/auth$route") "/auth$route" else route
    val label = "${method.value} ${target.protocol.name}://${target.host}:${target.port}$path" +
        if (query.isEmpty()) "" else "?$query"
    attributes.put(recordingKey, Recording(writer, target, label, route == PROFILE))
    writer.logDetails {
        val requestHeaders = headers.build()
        val payload = if (body == null) "" else " ${Projection(target, requestHeaders).sync(body)}"
        "--> $label${requestHeaders.diagnosticHeaders()}$payload"
    }
}

/**
 * Uses the endpoint's parsed JSON, with no fallback to raw text. Large sync pages get one summary
 * followed by batches so we never format a whole page of long notes into a single string.
 */
@HiddenFromObjC
fun HttpResponse.logSyncResponse(body: JsonObject? = null, errorCode: String? = null, mutationIndex: Int? = null) {
    val recording = request.attributes.getOrNull(recordingKey) ?: return
    if (request.url != recording.url) return // Never follow a redirect into another endpoint's payload.
    val data = body?.get("data") as? JsonObject
    val largePage = (data?.get("mutations") as? JsonArray)?.takeIf {
        !recording.profile && status.isSuccess() && it.size > MUTATIONS_PER_RECORD
    }
    val projection by lazy(LazyThreadSafetyMode.NONE) { Projection(request.url, request.headers, headers) }
    recording.writer.logDetails {
        val payload = if (body != null && status.isSuccess()) {
            if (recording.profile) projection.profile(body) else projection.sync(body, includeMutations = largePage == null)
        } else {
            // An arbitrary server code or message can echo credentials, even on the sync host.
            buildJsonObject {
                if (errorCode in syncErrors) put("code", errorCode)
                mutationIndex?.let { put("mutationIndex", it) }
            }
        }
        "<-- ${status.value} ${recording.label}${headers.diagnosticHeaders()} $payload"
    }
    if (largePage == null) return
    for (start in largePage.indices step MUTATIONS_PER_RECORD) {
        recording.writer.logDetails {
            val end = minOf(start + MUTATIONS_PER_RECORD, largePage.size)
            val batch = projection.mutationBatch(largePage.subList(start, end))
            "<-- ${recording.label} mutations ${start + 1}-$end/${largePage.size} $batch"
        }
    }
}

private fun StringValues.diagnosticHeaders(): String = buildString {
    if (get(HttpHeaders.ContentType)?.substringBefore(';')?.trim().equals("application/json", ignoreCase = true)) {
        append(" Content-Type=application/json")
    }
    for (name in listOf(HttpHeaders.ContentLength, HttpHeaders.RetryAfter)) {
        get(name)?.toLongOrNull()?.let { append(" $name=$it") }
    }
}

// Project the wire schema, never arbitrary keys, error messages, avatar URLs or opaque metadata.
// In particular a new field added by the backend is private until explicitly reviewed here.
private class Projection(url: Url, vararg headers: StringValues) {
    // Also hide credentials reflected in an otherwise permitted text field.
    private val credentials = buildSet {
        url.user?.let { add(it) }
        url.password?.let { add(it) }
        url.parameters.forEach { name, values -> if (name !in syncParameters) addAll(values) }
        for (values in headers) {
            for (name in credentialHeaders) {
                values.getAll(name)?.forEach { add(it.substringAfter(' ').trim()) }
            }
            values.getAll(HttpHeaders.Cookie)?.forEach { line ->
                line.split(';').forEach { add(it.substringAfter('=').trim()) }
            }
            values.getAll(HttpHeaders.SetCookie)?.forEach { add(it.substringBefore(';').substringAfter('=').trim()) }
        }
        remove("")
    }

    fun profile(root: JsonObject) = buildJsonObject {
        fields(root, "success")
        (root["data"] as? JsonObject)?.let {
            put("data", buildJsonObject { fields(it, "id", "firstName", "lastName", "fullName", "email") })
        }
    }

    fun sync(root: JsonObject, includeMutations: Boolean = true) = buildJsonObject {
        fields(root, "success")
        if (includeMutations) mutations(root)
        (root["data"] as? JsonObject)?.let {
            put("data", buildJsonObject {
                fields(it, "lastMutationAt", "hasMore")
                if (includeMutations) mutations(it)
            })
        }
    }

    private fun JsonObjectBuilder.mutations(source: JsonObject) {
        val mutations = source["mutations"] as? JsonArray ?: return
        put("mutations", mutationBatch(mutations))
    }

    fun mutationBatch(values: List<JsonElement>) = JsonArray(values.mapNotNull { (it as? JsonObject)?.let(::mutation) })

    private fun mutation(value: JsonObject) = buildJsonObject {
        fields(value, "type", "resource", "resourceId", "timestamp")
        val resource = (value["resource"] as? JsonPrimitive)?.content ?: return@buildJsonObject
        val data = value["data"] as? JsonObject ?: return@buildJsonObject
        resourceData(resource, data)?.let { put("data", it) }
    }

    private fun resourceData(resource: String, data: JsonObject): JsonObject? {
        return buildJsonObject {
            when (resource) {
                "COLLECTION" -> {
                    fields(data, "name", "slug", "isDefault", "isSystem", "isPrivate")
                    metadataSource(data)
                }
                "BOOKMARK" -> fields(
                    data, "bookmarkType", "bookmarkGroup", "isInDefaultCollection", "isReading",
                    "type", "key", "verseNumber", "mushaf", "mushafId"
                )
                "COLLECTION_BOOKMARK" -> fields(data, "collectionId", "bookmarkId", "type", "key", "verseNumber", "mushaf", "mushafId")
                "READING_SESSION" -> fields(data, "chapterNumber", "verseNumber")
                "READING_BOOKMARK" -> {
                    fields(data, "slot", "name", "mushafId", "type", "group", "key", "verseNumber")
                    metadataSource(data)
                }
                "NOTE" -> {
                    // FULL keeps the wire text, including links and any secrets the user wrote.
                    (data["body"] as? JsonPrimitive)?.takeIf { it.isString }?.let { put("body", it) }
                    fields(data, "source", "saveToQR", "archivedAt")
                    (data["ranges"] as? JsonArray)?.let {
                        put("ranges", JsonArray(it.filterIsInstance<JsonPrimitive>().map(::clean)))
                    }
                }
                else -> return null
            }
            fields(data, "clientCreatedAt", "clientUpdatedAt")
        }
    }

    private fun JsonObjectBuilder.metadataSource(data: JsonObject) {
        (data["metadata"] as? JsonObject)?.let {
            put("metadata", buildJsonObject { fields(it, "source") })
        }
    }

    private fun JsonObjectBuilder.fields(source: JsonObject, vararg names: String) {
        for (name in names) (source[name] as? JsonPrimitive)?.let { put(name, clean(it)) }
    }

    private fun clean(value: JsonPrimitive): JsonPrimitive {
        val text = value.content
        return if (credentials.any { it in text } || credentialPattern.containsMatchIn(text)) {
            JsonPrimitive("[redacted]")
        } else value
    }
}

private val credentialHeaders = listOf(
    HttpHeaders.Authorization, HttpHeaders.ProxyAuthorization, "x-auth-token", "x-client-id", "x-api-key"
)

// Drop a whole field rather than trying to find the end of embedded credentials or a signed URL.
private val credentialPattern = Regex(
    """(?i)\b(bearer|basic)\s+|(?:token|password|secret|authorization|cookie|code|verifier|api[_-]?key)["'\s]*[:=]|://|\beyJ[\w-]+\."""
)
