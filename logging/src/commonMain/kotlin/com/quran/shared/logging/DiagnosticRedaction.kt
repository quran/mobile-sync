package com.quran.shared.logging

import io.ktor.http.HttpHeaders
import io.ktor.http.URLDecodeException
import io.ktor.http.Url
import io.ktor.http.decodeURLQueryComponent
import io.ktor.util.StringValues
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.io.encoding.Base64

private const val REDACTED = "[redacted]"
private const val MIN_SECRET_MATCH_LENGTH = 8
private const val MAX_DEPTH = 64
private const val PREVIEW_BYTES = 64 * 1_024
private const val TRUNCATION = " ...[truncated]... "
private val credentialFields = setOf(
    "token", "accesstoken", "refreshtoken", "idtoken", "idtokenhint", "xauthtoken", "authtoken",
    "password", "clientsecret", "codeverifier", "authorization", "proxyauthorization", "cookie", "setcookie",
    "apikey", "xapikey", "clientid", "xclientid", "secret"
)

private fun String.normalizedName() = lowercase().replace("_", "").replace("-", "")
private fun String.isCredentialField() = normalizedName() in credentialFields

// Also catch vendor-prefixed credential headers such as X-Amz-Security-Token.
private val sensitiveHeaderSuffixes = listOf(
    "authorization", "authenticationinfo", "auth", "token", "tokenhint", "apikey", "clientid",
    "secret", "password", "cookie", "cookie2", "sessionid", "signature", "codeverifier",
    "csrf", "xsrf", "accesskey", "credentials"
)

internal fun String.isCredentialHeader(): Boolean {
    if (equals(HttpHeaders.WWWAuthenticate, ignoreCase = true) ||
        equals(HttpHeaders.ProxyAuthenticate, ignoreCase = true)
    ) return true
    val name = normalizedName()
    return sensitiveHeaderSuffixes.any { name.endsWith(it) }
}

// Short values such as lang=en or a CORS flag's true would otherwise mask unrelated keys, every
// matching boolean and whole notes. Credential headers themselves are always excluded.
private fun MutableSet<String>.addSecret(value: String) {
    if (value.length >= MIN_SECRET_MATCH_LENGTH) add(value)
}

private fun MutableSet<String>.addCookieValue(pair: String) =
    addSecret(pair.substringAfter('=', "").trim().removeSurrounding("\""))

// Keep ordinary links in sync payloads and gateway HTML. OAuth, profiles and exceptions
// may contain private callback URLs, so those also exclude URLs without recognizable secrets.
private val sensitiveText = Regex(
    """(?i)\b(bearer|basic)\s+|(?:token(?:[_-]?hint)?|password|secret|authorization|cookie|verifier|api[_-]?key|client[_-]?id)[\\"'\s]*[:=]|[?&](?:code|state|signature|sig|x-amz-signature)=|\beyJ[\w-]+\."""
)

/**
 * Scoped to one call. Never retain request credentials on a logger or in a recording.
 *
 * Echo checks use what the call sent, plus cookies the server set. Other response headers are
 * not secrets we hold, and a name like Access-Control-Allow-Credentials would otherwise turn `true`
 * into a credential.
 */
internal class DiagnosticRedaction(
    url: Url? = null,
    requestHeaders: StringValues? = null,
    responseHeaders: StringValues? = null,
    form: StringValues? = null
) {
    private val credentials = buildSet {
        url?.user?.let(::addSecret)
        url?.password?.let(::addSecret)
        url?.parameters?.forEach { name, values -> if (name !in syncParameters) values.forEach(::addSecret) }
        form?.forEach { name, values ->
            if (name.isCredentialField() || name == "code" || name == "state") values.forEach(::addSecret)
        }
        requestHeaders?.forEach { name, entries ->
            if (!name.isCredentialHeader()) return@forEach
            for (header in entries) {
                if (name.equals(HttpHeaders.Cookie, ignoreCase = true)) {
                    header.split(';').forEach { addCookieValue(it) }
                    continue
                }
                val value = header.substringAfter(' ').trim()
                addSecret(value)
                if (header.startsWith("Basic ", ignoreCase = true)) {
                    val decoded = runCatching { Base64.decode(value).decodeToString() }.getOrNull()
                    decoded?.substringBefore(':', "")?.let(::addSecret)
                    decoded?.substringAfter(':', "")?.let(::addSecret)
                }
            }
        }
        responseHeaders?.getAll(HttpHeaders.SetCookie)?.forEach { addCookieValue(it.substringBefore(';')) }
    }

    fun text(value: String): String = if ("://" in value) REDACTED else syncText(value)

    // Relative and query-only URI references can appear in any header, including a list of links.
    fun headerValue(value: String): String = if ('?' in value) REDACTED else text(value)

    // Compare form-encoded echoes after one decode. Keep the original text for display and
    // check it too, since a literal '+' in an unencoded credential would decode as a space.
    fun oauthText(value: String): String {
        if ('%' !in value && '+' !in value) return text(value)
        val decoded = try {
            value.decodeURLQueryComponent(plusIsSpace = true)
        } catch (_: URLDecodeException) {
            return REDACTED
        }
        return if (text(decoded) == REDACTED) REDACTED else text(value)
    }

    private fun syncText(value: String): String =
        if (credentials.any { it in value } || sensitiveText.containsMatchIn(value)) REDACTED else value

    // At most three UTF-8 bytes per UTF-16 code unit. Avoid encoding every JSON number and boolean.
    private fun String.fitsPreview() = length <= PREVIEW_BYTES / 3 ||
        (length <= PREVIEW_BYTES && encodeToByteArray().size <= PREVIEW_BYTES)

    fun preview(value: String): String {
        if (value.fitsPreview()) return syncText(value)

        // Look past both cuts for credentials that would otherwise be partially visible.
        val headSize = PREVIEW_BYTES / 2
        val tailSize = PREVIEW_BYTES - headSize - TRUNCATION.length
        val overlap = credentials.maxOfOrNull { it.length } ?: 1
        val head = syncText(value.take(headSize + overlap))
        val tail = syncText(value.takeLast(tailSize + overlap))
        if (head == REDACTED || tail == REDACTED) return REDACTED

        // Encode only the two windows. Discard partial UTF-8 characters at their inner edges.
        val start = head.encodeToByteArray()
        val end = tail.encodeToByteArray()
        return start.decodeToString(endIndex = headSize).removeSuffix("\uFFFD") + TRUNCATION +
            end.decodeToString(startIndex = end.size - tailSize).removePrefix("\uFFFD")
    }

    fun primitive(value: JsonPrimitive, profile: Boolean = false): JsonPrimitive {
        // The parser also accepts bare text as a non-string primitive. Keep safe numbers, booleans and null intact.
        val content = value.content
        val filtered = when {
            profile && !value.isString && !content.fitsPreview() -> REDACTED
            profile -> text(content)
            !value.isString -> preview(content)
            else -> syncText(content)
        }
        return if (filtered == content) value else JsonPrimitive(filtered)
    }

    // Keep malformed shapes, new fields and unknown resources intact. Only an actual request
    // credential warrants hiding a note body, not a link or password-like text the user wrote.
    fun sync(value: JsonElement): JsonElement = filter(value, depth = 0)

    private fun filter(value: JsonElement, depth: Int, noteData: Boolean = false): JsonElement {
        if (depth > MAX_DEPTH) return JsonPrimitive(REDACTED)
        return when (value) {
            is JsonObject -> buildJsonObject {
                val note = (value["resource"] as? JsonPrimitive)?.content == "NOTE"
                var maskedKeys = 0
                for ((key, field) in value) {
                    var safeKey = key
                    if (credentials.any { it in key }) {
                        // Reserve all original names, including those we haven't written yet.
                        do {
                            safeKey = "$REDACTED#${++maskedKeys}"
                        } while (safeKey in value)
                    }
                    val filtered = when {
                        key.isCredentialField() -> JsonPrimitive(REDACTED)
                        noteData && key == "body" && field is JsonPrimitive && field.isString ->
                            if (credentials.any { it in field.content }) JsonPrimitive(REDACTED) else field
                        else -> filter(field, depth + 1, noteData = note && key == "data")
                    }
                    put(safeKey, filtered)
                }
            }
            is JsonArray -> JsonArray(value.map { filter(it, depth + 1) })
            is JsonPrimitive -> primitive(value)
        }
    }
}
