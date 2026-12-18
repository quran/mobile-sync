package com.quran.shared.logging

import io.ktor.client.HttpClientConfig
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.isSaved
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.HttpSendPipeline
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.statement.bodyAsText
import io.ktor.client.utils.unwrapCancellationException
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.http.encodedPath
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException
import kotlin.native.HiddenFromObjC
import kotlin.time.TimeSource

/**
 * Summarizes each call. Only FULL can include a token or revocation error, never the token response.
 * The sync and profile endpoints opt into extra details separately.
 * Build these directly from the call. Formatted HTTP dumps can include secrets even on their first
 * line (a redirect URL, custom status text or an exception message). [redact] only sees safe summaries.
 */
@HiddenFromObjC
fun HttpClientConfig<*>.installHttpLogging(tag: String, redact: (String) -> String = { it }) {
    val logger = mobileSyncLogger(tag)
    install(createClientPlugin("MobileSyncHttpLogging") {
        client.attributes.put(logsAtSend, Unit)
        client.sendPipeline.intercept(HttpSendPipeline.Monitoring) {
            context.logPreparedSyncRequest(subject as? OutgoingContent)
            val request = context.logLabel()
            val authWriter = when (request) {
                "POST /oauth2/token", "POST /oauth2/revoke" -> fullDebugWriter()
                else -> null
            }
            logger.i { redact("--> $request") }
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
            if (call != null) {
                logger.i { redact("<-- ${call.response.status.value} $request (${start.elapsedNow().inWholeMilliseconds}ms)") }
                if (authWriter != null && call.response.status.value in 400..599 && call.response.isSaved) {
                    authWriter.logDetails(tag) { call.oauthError(request) }
                }
            }
        }
    })
}

// Only inspect an already buffered failure so the OIDC library still receives the original response.
private suspend fun HttpClientCall.oauthError(label: String): String? {
    val body = Json.parseToJsonElement(response.bodyAsText()) as? JsonObject ?: return null
    val code = (body["error"] as? JsonPrimitive)?.takeIf { it.isString } ?: return null
    val form = (request.content as? FormDataContent)?.formData
    val redaction = DiagnosticRedaction(request.url, request.headers, response.headers, form = form)
    val error = buildJsonObject {
        put("error", redaction.oauthText(code.content))
        val description = body["error_description"] as? JsonPrimitive
        if (description?.isString == true) put("error_description", redaction.oauthText(description.content))
    }
    return "<-- ${response.status.value} $label $error"
}

private fun HttpRequestBuilder.logLabel(): String {
    val method = when (this.method) {
        HttpMethod.Get -> "GET"
        HttpMethod.Post -> "POST"
        else -> "OTHER"
    }
    val path = url.encodedPath
    val route = routes.firstOrNull { path.endsWith(it) } ?: "other"
    return "$method $route"
}

private val routes = listOf(
    "/v1/sync", "/v1/users/profile", "/oauth2/token", "/oauth2/revoke", "/oauth2/sessions/logout", "/oauth2/auth"
)
