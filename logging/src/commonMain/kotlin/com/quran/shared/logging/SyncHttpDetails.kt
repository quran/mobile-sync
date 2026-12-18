package com.quran.shared.logging

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.request
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headers
import io.ktor.http.isSuccess
import io.ktor.util.AttributeKey
import io.ktor.util.StringValues
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.native.HiddenFromObjC

private const val PROFILE = "/v1/users/profile"
private const val SYNC = "/v1/sync"
private const val MUTATIONS_PER_RECORD = 20
internal val syncParameters = listOf("mutationsSince", "page", "limit", "lastMutationAt")

internal val logsAtSend = AttributeKey<Unit>("MobileSyncLogsAtSend")
private val recordingKey = AttributeKey<Recording>("MobileSyncRecording")
private class Recording(
    val writer: DiagnosticLogWriter,
    val url: Url,
    val label: String,
    val profile: Boolean,
    val body: JsonObject?,
    val logAtSend: Boolean
)

/** Pass the sending [client] to include headers added by Ktor. Only record the endpoint's own JSON. */
@HiddenFromObjC
fun HttpRequestBuilder.logSyncRequest(body: JsonObject? = null, client: HttpClient? = null) {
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
    val recording = Recording(writer, target, label, route == PROFILE, body, client?.attributes?.contains(logsAtSend) == true)
    attributes.put(recordingKey, recording)
    // Ktor adds default headers after the request block. Standalone clients without the plugin
    // can still record the headers explicitly supplied by the caller.
    if (!recording.logAtSend) recording.logRequest(headers)
}

internal fun HttpRequestBuilder.logPreparedSyncRequest(content: OutgoingContent?) {
    val recording = attributes.getOrNull(recordingKey) ?: return
    if (recording.logAtSend && url.build() == recording.url) recording.logRequest(headers, content)
}

private fun Recording.logRequest(supplied: HeadersBuilder, content: OutgoingContent? = null) {
    writer.logDetails {
        val requestHeaders = headers {
            appendAll(supplied.build())
            if (content != null) {
                appendAll(content.headers)
                content.contentType?.let { set(HttpHeaders.ContentType, it.toString()) }
                content.contentLength?.let { set(HttpHeaders.ContentLength, it.toString()) }
            }
        }
        val redaction = DiagnosticRedaction(url, requestHeaders)
        val payload = if (body == null || profile) "" else " ${redaction.sync(body)}"
        "--> $label${requestHeaders.diagnosticHeaders(redaction)}$payload"
    }
}

/**
 * Use the endpoint's JSON even for errors and unexpected response shapes. Only sync accepts a
 * bounded preview when parsing fails. Profiles always use a small set of fields on success.
 */
@HiddenFromObjC
fun HttpResponse.logSyncResponse(body: JsonElement? = null, malformedText: String? = null) {
    val recording = request.attributes.getOrNull(recordingKey) ?: return
    if (request.url != recording.url) return // Never follow a redirect into another endpoint's payload.
    val root = body as? JsonObject
    val data = root?.get("data") as? JsonObject
    val largePage = (data?.get("mutations") as? JsonArray)?.takeIf {
        !recording.profile && it.size > MUTATIONS_PER_RECORD
    }
    val redaction by lazy(LazyThreadSafetyMode.NONE) { DiagnosticRedaction(request.url, request.headers, headers) }
    recording.writer.logDetails {
        val payload = when {
            recording.profile -> if (status.isSuccess() && root != null) redaction.profile(root) else ""
            largePage != null -> {
                // Remove the array before filtering or serializing. A page can contain 1,000 long notes.
                redaction.sync(JsonObject(root + ("data" to JsonObject(data - "mutations"))))
            }
            body != null -> redaction.sync(body)
            malformedText != null -> "invalid JSON, preview=" + JsonPrimitive(redaction.preview(malformedText))
            else -> ""
        }
        "<-- ${status.value} ${recording.label}${headers.diagnosticHeaders(redaction)} $payload"
    }
    if (largePage == null) return
    for (start in largePage.indices step MUTATIONS_PER_RECORD) {
        recording.writer.logDetails {
            val end = minOf(start + MUTATIONS_PER_RECORD, largePage.size)
            val batch = redaction.sync(JsonArray(largePage.subList(start, end)))
            "<-- ${recording.label} mutations ${start + 1}-$end/${largePage.size} $batch"
        }
    }
}

private fun StringValues.diagnosticHeaders(redaction: DiagnosticRedaction): String = buildString {
    this@diagnosticHeaders.forEach { name, values ->
        if (name.isCredentialHeader()) return@forEach
        for (value in values) {
            // Content-Type parameters can contain arbitrary data such as multipart boundaries.
            val text = redaction.headerValue(value)
            val safeValue = if (name.equals(HttpHeaders.ContentType, ignoreCase = true)) text.substringBefore(';').trim() else text
            append(" ${redaction.text(name)}=$safeValue")
        }
    }
}

private fun DiagnosticRedaction.profile(root: JsonObject) = buildJsonObject {
    (root["success"] as? JsonPrimitive)?.takeUnless { it.isString }?.let { put("success", primitive(it, profile = true)) }
    val data = root["data"] as? JsonObject ?: return@buildJsonObject
    put("data", buildJsonObject {
        for (field in listOf("id", "firstName", "lastName", "fullName", "email")) {
            val value = data[field] as? JsonPrimitive ?: continue
            put(field, primitive(value, profile = true))
        }
    })
}
