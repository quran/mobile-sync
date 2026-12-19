package com.quran.shared.logging

import io.ktor.client.HttpClientConfig
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.isSaved
import io.ktor.client.request.HttpSendPipeline
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.statement.bodyAsText
import io.ktor.client.utils.unwrapCancellationException
import io.ktor.http.DEFAULT_PORT
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.encodedPath
import io.ktor.util.AttributeKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException
import kotlin.native.HiddenFromObjC
import kotlin.time.TimeSource

private const val SYNC = "/v1/sync"
internal const val PROFILE = "/v1/users/profile"
private val routes = listOf(SYNC, PROFILE, "/oauth2/token", "/oauth2/revoke", "/oauth2/sessions/logout", "/oauth2/auth")
private val syncRequests = setOf("GET $SYNC", "POST $SYNC", "GET $PROFILE")
private val recordingKey = AttributeKey<DiagnosticLogWriter>("MobileSyncRecording")

/** Log summaries and filtered OAuth errors. Sync and profile details require a configured base URL. */
@HiddenFromObjC
fun HttpClientConfig<*>.installHttpLogging(tag: String, redact: (String) -> String = { it }) =
    installHttpLogging(tag, syncBaseUrl = null, redact = redact)

/** Limit FULL sync and profile details to the exact endpoints under the absolute [syncBaseUrl]. */
@HiddenFromObjC
fun HttpClientConfig<*>.installHttpLogging(tag: String, syncBaseUrl: String?, redact: (String) -> String = { it }) {
    val syncBase = syncBaseUrl?.let { base ->
        URLBuilder(base).takeIf { it.protocolOrNull != null && it.host.isNotEmpty() }?.build()
    }
    val logger = mobileSyncLogger(tag)
    install(createClientPlugin("MobileSyncHttpLogging") {
        // Consume the writer on the first send. Check the resolved destination on every send
        // because other Ktor plugins can copy a builder before we consume its attributes.
        onRequest { request, _ ->
            fullDebugWriter()?.let { request.attributes.put(recordingKey, it) }
        }
        client.sendPipeline.intercept(HttpSendPipeline.Monitoring) {
            val writer = context.attributes.takeOrNull(recordingKey)
            val path = context.url.encodedPath
            val route = routes.firstOrNull { path.endsWith(it) } ?: "other"
            val method = when (context.method) {
                HttpMethod.Get -> "GET"
                HttpMethod.Post -> "POST"
                else -> "OTHER"
            }
            val request = "$method $route"
            logger.i { redact("--> $request") }
            val recordSync = writer != null && request in syncRequests && syncBase?.matches(context.url, route) == true
            if (recordSync) writer.logDetails(tag) { context.syncRequestDetails(route) }
            val start = TimeSource.Monotonic.markNow()
            val call = try {
                proceed() as? HttpClientCall
            } catch (cause: Throwable) {
                val failure = cause.unwrapCancellationException()
                val elapsed = start.elapsedNow().inWholeMilliseconds
                val message = redact("<-- HTTP FAILED $request (${elapsed}ms): ${failure::class.simpleName}")
                if (failure is CancellationException) logger.i { message } else logger.w { message }
                throw cause
            }
            val response = call?.response ?: return@intercept
            logger.i { redact("<-- ${response.status.value} $request (${start.elapsedNow().inWholeMilliseconds}ms)") }
            if (writer == null || !response.isSaved) return@intercept
            if (recordSync) {
                // Ktor can still rewrite the request after monitoring. Only apply the original
                // route's filtering to a response from that same endpoint and method.
                val sent = call.request
                if (sent.method.value != method || !syncBase.matches(URLBuilder(sent.url), route)) return@intercept
                writer.whileRecording { writer.logSyncResponse(tag, route, response) }
            } else if (syncBaseUrl == null && response.status.value in 400..599 &&
                (request == "POST /oauth2/token" || request == "POST /oauth2/revoke")
            ) {
                writer.logDetails(tag) { call.oauthError(request) }
            }
        }
    })
}

private fun Url.matches(target: URLBuilder, route: String): Boolean =
    protocol == target.protocol && host.equals(target.host, ignoreCase = true) &&
        port == (target.port.takeUnless { it == DEFAULT_PORT } ?: target.protocol.defaultPort) &&
        target.encodedPath == encodedPath.trimEnd('/') + route

// Only inspect an already buffered failure so the OIDC library still receives the original response.
private suspend fun HttpClientCall.oauthError(label: String): String? {
    val body = Json.parseToJsonElement(response.bodyAsText()) as? JsonObject ?: return null
    val code = (body["error"] as? JsonPrimitive)?.takeIf { it.isString } ?: return null
    val form = (request.content as? FormDataContent)?.formData
    val redaction = DiagnosticRedaction(request.url, request.headers, responseHeaders = response.headers, form = form)
    val error = buildJsonObject {
        put("error", redaction.oauthText(code.content))
        val description = body["error_description"] as? JsonPrimitive
        if (description?.isString == true) put("error_description", redaction.oauthText(description.content))
    }
    return "<-- ${response.status.value} $label $error"
}
