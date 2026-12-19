package com.quran.shared.logging

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.headers
import io.ktor.http.isSuccess
import io.ktor.util.StringValues
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

private const val MUTATIONS_PER_RECORD = 20
internal val syncParameters = listOf("mutationsSince", "page", "limit", "lastMutationAt")

private fun Url.label(method: HttpMethod, route: String): String {
    val path = if (encodedPath == "/auth$route") encodedPath else route
    val query = syncParameters.mapNotNull { key ->
        parameters[key]?.toLongOrNull()?.let { "$key=$it" }
    }.joinToString("&")
    return "${method.value} ${protocol.name}://$host:$port$path" +
        if (query.isEmpty()) "" else "?$query"
}

// Ktor has resolved default URLs and headers and rendered the sync POST as TextContent by now.
internal fun HttpRequestBuilder.syncRequestDetails(route: String): String {
    val target = Url(url)
    val content = body as OutgoingContent
    val supplied = headers {
        appendAll(headers.build())
        appendAll(content.headers)
        content.contentType?.let { set(HttpHeaders.ContentType, it.toString()) }
        content.contentLength?.let { set(HttpHeaders.ContentLength, it.toString()) }
    }
    val redaction = DiagnosticRedaction(target, supplied)
    val payload = if (method == HttpMethod.Post && content is TextContent) {
        " ${redaction.sync(Json.parseToJsonElement(content.text))}"
    } else ""
    return "--> ${target.label(method, route)}${supplied.diagnosticHeaders(redaction)}$payload"
}

internal suspend fun DiagnosticLogWriter.logSyncResponse(tag: String, route: String, response: HttpResponse) {
    val url = response.request.url
    val redaction = DiagnosticRedaction(url, response.request.headers, responseHeaders = response.headers)
    val label = url.label(response.request.method, route)
    val prefix = "<-- ${response.status.value} $label${response.headers.diagnosticHeaders(redaction)}"
    val profile = route == PROFILE
    // Redirect bodies can repeat the full destination URL, including its private query parameters.
    if (response.status.value in 300..399 || (profile && !response.status.isSuccess())) {
        return logDetails(tag) { prefix }
    }

    val text = response.bodyAsText()
    val body = try {
        Json.parseToJsonElement(text)
    } catch (_: IllegalArgumentException) {
        return logDetails(tag) {
            if (profile) prefix else "$prefix invalid JSON, preview=" + JsonPrimitive(redaction.preview(text))
        }
    }
    val root = body as? JsonObject
    if (profile) return logDetails(tag) {
        if (root == null) prefix else "$prefix ${redaction.profile(root)}"
    }

    val data = root?.get("data") as? JsonObject
    val page = data?.get("mutations") as? JsonArray
    if (page == null || page.size <= MUTATIONS_PER_RECORD) {
        return logDetails(tag) { "$prefix ${redaction.sync(body)}" }
    }
    // Keep every note, but never format an entire first-sync page as one string.
    logDetails(tag) {
        val metadata = JsonObject(root + ("data" to JsonObject(data - "mutations")))
        "$prefix ${redaction.sync(metadata)}"
    }
    for (start in page.indices step MUTATIONS_PER_RECORD) {
        logDetails(tag) {
            val end = minOf(start + MUTATIONS_PER_RECORD, page.size)
            val batch = redaction.sync(JsonArray(page.subList(start, end)))
            "<-- $label mutations ${start + 1}-$end/${page.size} $batch"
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
