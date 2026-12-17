package com.quran.shared.logging

import io.ktor.client.HttpClientConfig
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.HttpSendPipeline
import io.ktor.client.utils.unwrapCancellationException
import io.ktor.http.HttpMethod
import io.ktor.http.encodedPath
import kotlin.coroutines.cancellation.CancellationException
import kotlin.native.HiddenFromObjC
import kotlin.time.TimeSource

/**
 * Logs only a known method and route, status number, elapsed time and failure type in both modes.
 * The sync and profile endpoints opt into extra details separately, after parsing their own payloads.
 * Build these directly from the call. Formatted HTTP dumps can include secrets even on their first
 * line (a redirect URL, custom status text or an exception message). [redact] only sees safe summaries.
 */
@HiddenFromObjC
fun HttpClientConfig<*>.installHttpLogging(tag: String, redact: (String) -> String = { it }) {
    val logger = mobileSyncLogger(tag)
    install(createClientPlugin("MobileSyncHttpLogging") {
        client.sendPipeline.intercept(HttpSendPipeline.Monitoring) {
            val request = context.logLabel()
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
            }
        }
    })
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
