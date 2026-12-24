package com.quran.shared.auth.model

import kotlin.native.HiddenFromObjC
import kotlinx.io.IOException
import org.publicvalue.multiplatform.oidc.OpenIdConnectException

/**
 * Non-PII metadata describing a platform authentication failure, such as an iOS
 * `ASWebAuthenticationSession` `NSError` domain and code.
 */
data class PlatformAuthenticationError(
    val domain: String,
    val code: Long? = null,
    val reason: String? = null
) {
    /** Formats a log- and telemetry-safe summary containing only non-PII metadata. */
    fun formatSummary(): String = buildList {
        add("domain=$domain")
        if (code != null) add("code=$code")
        if (!reason.isNullOrBlank()) add("reason=$reason")
    }.joinToString(", ")
}

/**
 * Internal cause carrying structured non-PII [platformError] metadata across the OIDC flow layer.
 * When [isNetworkError] is true (for example, iOS `NSURLErrorDomain`), [asAuthenticationException]
 * maps the failure to [AuthenticationNetworkException] instead of [AuthenticationFailedException].
 */
@HiddenFromObjC
internal class PlatformAuthenticationCauseException(
    val platformError: PlatformAuthenticationError,
    val isNetworkError: Boolean = false
) : Exception("Web authentication session failed (${platformError.formatSummary()})")

/** Stable authentication failures exported to managed clients. */
sealed class AuthenticationException(
    message: String,
    cause: Throwable? = null,
    val platformError: PlatformAuthenticationError? = null
) : Exception(message, cause)

class AuthenticationCancelledException(
    cause: Throwable? = null
) : AuthenticationException("Authentication cancelled", cause)

class AuthenticationNetworkException(
    cause: Throwable,
    platformError: PlatformAuthenticationError?
) : AuthenticationException(
    message = cause.message ?: "Authentication network request failed",
    cause = cause,
    platformError = platformError
) {
    constructor(cause: Throwable) : this(cause, cause.platformAuthenticationErrorOrNull())
}

class AuthenticationFailedException(
    cause: Throwable,
    platformError: PlatformAuthenticationError?
) : AuthenticationException(
    message = cause.message ?: "Authentication failed",
    cause = cause,
    platformError = platformError
) {
    constructor(cause: Throwable) : this(cause, cause.platformAuthenticationErrorOrNull())
}

@HiddenFromObjC
fun Exception.asAuthenticationException(): AuthenticationException {
    if (this is AuthenticationException) return this
    if (this is OpenIdConnectException.AuthenticationCancelled) {
        return AuthenticationCancelledException(this)
    }
    val platformCause = platformAuthenticationCauseOrNull()
    val platformError = platformCause?.platformError
    return if (platformCause?.isNetworkError == true || hasNetworkCause()) {
        AuthenticationNetworkException(this, platformError)
    } else {
        AuthenticationFailedException(this, platformError)
    }
}

@HiddenFromObjC
internal fun Throwable.platformAuthenticationErrorOrNull(): PlatformAuthenticationError? =
    platformAuthenticationCauseOrNull()?.platformError

@HiddenFromObjC
internal fun sanitizePlatformErrorDomain(domain: String?): String {
    val trimmed = domain?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed.length > MAX_ERROR_DOMAIN_LENGTH) {
        return UNKNOWN_ERROR_DOMAIN
    }
    val isSafeIdentifier = trimmed.all { ch ->
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-'
    }
    return if (isSafeIdentifier) trimmed else UNKNOWN_ERROR_DOMAIN
}

private fun Throwable.platformAuthenticationCauseOrNull(): PlatformAuthenticationCauseException? {
    var current: Throwable? = this
    repeat(MAX_CAUSE_DEPTH) {
        when (val cause = current) {
            null -> return null
            is PlatformAuthenticationCauseException -> return cause
            else -> current = cause.cause.takeUnless { it === cause }
        }
    }
    return null
}

private fun Throwable.hasNetworkCause(): Boolean {
    var current: Throwable? = this
    repeat(MAX_CAUSE_DEPTH) {
        when (val cause = current) {
            null -> return false
            is IOException -> return true
            else -> current = cause.cause.takeUnless { it === cause }
        }
    }
    return false
}

private const val MAX_CAUSE_DEPTH = 16
private const val MAX_ERROR_DOMAIN_LENGTH = 128
internal const val UNKNOWN_ERROR_DOMAIN = "unknown"
