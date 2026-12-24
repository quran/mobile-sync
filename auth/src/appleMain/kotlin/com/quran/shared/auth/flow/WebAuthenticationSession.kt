package com.quran.shared.auth.flow

import com.quran.shared.auth.model.PlatformAuthenticationError
import com.quran.shared.auth.model.sanitizePlatformErrorDomain
import com.quran.shared.logging.mobileSyncLogger
import io.ktor.http.Url
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.publicvalue.multiplatform.oidc.OpenIdConnectException
import org.publicvalue.multiplatform.oidc.preferences.Preferences
import org.publicvalue.multiplatform.oidc.preferences.setResponseUri
import platform.AuthenticationServices.ASPresentationAnchor
import platform.AuthenticationServices.ASWebAuthenticationPresentationContextProvidingProtocol
import platform.AuthenticationServices.ASWebAuthenticationSession
import platform.AuthenticationServices.ASWebAuthenticationSessionErrorCodeCanceledLogin
import platform.AuthenticationServices.ASWebAuthenticationSessionErrorCodePresentationContextInvalid
import platform.AuthenticationServices.ASWebAuthenticationSessionErrorCodePresentationContextNotProvided
import platform.AuthenticationServices.ASWebAuthenticationSessionErrorDomain
import platform.Foundation.NSError
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorDomain
import platform.UIKit.UIApplication
import platform.UIKit.UISceneActivationStateForegroundActive
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.darwin.NSObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val logger = mobileSyncLogger("WebAuthenticationSession")

internal const val DEFAULT_WEB_AUTH_SESSION_ERROR_DOMAIN =
    "com.apple.AuthenticationServices.WebAuthenticationSession"
internal const val REASON_PRESENTATION_CONTEXT_NOT_PROVIDED = "presentationContextNotProvided"
internal const val REASON_PRESENTATION_CONTEXT_INVALID = "presentationContextInvalid"
internal const val REASON_SESSION_START_FAILED = "sessionStartFailed"
internal const val REASON_MISSING_CALLBACK_AND_ERROR = "missingCallbackAndError"

internal sealed interface WebAuthenticationSessionResult {
    data class Callback(val url: NSURL) : WebAuthenticationSessionResult
    data object Cancelled : WebAuthenticationSessionResult
    data class Failed(
        val error: PlatformAuthenticationError,
        val isNetworkError: Boolean = false,
    ) : WebAuthenticationSessionResult
}

internal sealed interface WebAuthenticationSessionOutcome {
    data object Completed : WebAuthenticationSessionOutcome
    data object Cancelled : WebAuthenticationSessionOutcome
    data class Failed(
        val error: PlatformAuthenticationError,
        val isNetworkError: Boolean = false,
    ) : WebAuthenticationSessionOutcome
}

private class RetainedSession(
    val session: ASWebAuthenticationSession,
    val presentationContextProvider: KeyWindowPresentationContextProvider,
)

/**
 * The last session and its (weakly referenced) presentation provider, kept until the next session replaces it:
 * releasing it on completion, before the sheet's dismissal animation ends, crashes in UIKit (FB12132525). Set only
 * after `start()` succeeds, so a failed start never releases a sheet that may still be on screen. Main thread only.
 */
private var currentSession: RetainedSession? = null

/**
 * Classifies the `(callbackUrl, error)` pair returned by `ASWebAuthenticationSession` without reading
 * `NSError.localizedDescription` or `userInfo` (which can contain callback URLs, query parameters, or tokens).
 *
 * Only `ASWebAuthenticationSessionErrorDomain` with `ASWebAuthenticationSessionErrorCodeCanceledLogin` (1)
 * represents genuine user cancellation; every other error or missing callback is returned as [WebAuthenticationSessionResult.Failed].
 */
internal fun classifyWebAuthenticationSessionResult(
    callbackUrl: NSURL?,
    error: NSError?,
): WebAuthenticationSessionResult {
    if (error != null) {
        val webAuthDomain = ASWebAuthenticationSessionErrorDomain ?: DEFAULT_WEB_AUTH_SESSION_ERROR_DOMAIN
        val rawDomain = error.domain
        val code = error.code
        if (rawDomain == webAuthDomain && code == ASWebAuthenticationSessionErrorCodeCanceledLogin) {
            return WebAuthenticationSessionResult.Cancelled
        }
        val reason = if (rawDomain == webAuthDomain) {
            when (code) {
                ASWebAuthenticationSessionErrorCodePresentationContextNotProvided ->
                    REASON_PRESENTATION_CONTEXT_NOT_PROVIDED
                ASWebAuthenticationSessionErrorCodePresentationContextInvalid ->
                    REASON_PRESENTATION_CONTEXT_INVALID
                else -> null
            }
        } else {
            null
        }
        val urlErrorDomain = NSURLErrorDomain ?: "NSURLErrorDomain"
        return WebAuthenticationSessionResult.Failed(
            error = PlatformAuthenticationError(
                domain = sanitizePlatformErrorDomain(rawDomain),
                code = code,
                reason = reason,
            ),
            isNetworkError = rawDomain == urlErrorDomain,
        )
    }

    if (callbackUrl != null) {
        return WebAuthenticationSessionResult.Callback(callbackUrl)
    }

    return WebAuthenticationSessionResult.Failed(
        error = PlatformAuthenticationError(
            domain = sanitizePlatformErrorDomain(
                ASWebAuthenticationSessionErrorDomain ?: DEFAULT_WEB_AUTH_SESSION_ERROR_DOMAIN
            ),
            code = null,
            reason = REASON_MISSING_CALLBACK_AND_ERROR,
        ),
        isNetworkError = false,
    )
}

/**
 * Starts an iOS `ASWebAuthenticationSession` and stores the redirect back to [redirectUrl]'s scheme
 * in [preferences] as the response URI when authentication succeeds.
 */
internal suspend fun startWebAuthenticationSession(
    requestUrl: Url,
    redirectUrl: String,
    preferences: Preferences,
): WebAuthenticationSessionOutcome {
    val result = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine<WebAuthenticationSessionResult> { continuation ->
            val url = NSURL.URLWithString(requestUrl.toString())
            if (url == null) {
                continuation.resumeWithException(OpenIdConnectException.InvalidUrl(requestUrl.toString()))
                return@suspendCancellableCoroutine
            }
            val session = ASWebAuthenticationSession(
                uRL = url,
                callbackURLScheme = Url(redirectUrl).protocol.name,
                completionHandler = { callbackUrl, error ->
                    // May be called more than once (kalinjul/kotlin-multiplatform-oidc#89).
                    if (continuation.isActive) {
                        continuation.resume(classifyWebAuthenticationSessionResult(callbackUrl, error))
                    }
                },
            )
            val presentationContextProvider = KeyWindowPresentationContextProvider()
            session.presentationContextProvider = presentationContextProvider
            if (session.start()) {
                currentSession = RetainedSession(session, presentationContextProvider)
            } else if (continuation.isActive) {
                continuation.resume(
                    WebAuthenticationSessionResult.Failed(
                        error = PlatformAuthenticationError(
                            domain = sanitizePlatformErrorDomain(
                                ASWebAuthenticationSessionErrorDomain ?: DEFAULT_WEB_AUTH_SESSION_ERROR_DOMAIN
                            ),
                            code = null,
                            reason = REASON_SESSION_START_FAILED,
                        ),
                        isNetworkError = false,
                    )
                )
            }
        }
    }

    return when (result) {
        is WebAuthenticationSessionResult.Callback -> {
            preferences.setResponseUri(Url(result.url.toString()))
            WebAuthenticationSessionOutcome.Completed
        }
        WebAuthenticationSessionResult.Cancelled -> {
            logger.d { "Web authentication session cancelled by user" }
            WebAuthenticationSessionOutcome.Cancelled
        }
        is WebAuthenticationSessionResult.Failed -> {
            logger.d { "Web authentication session failed: ${result.error.formatSummary()}" }
            WebAuthenticationSessionOutcome.Failed(
                error = result.error,
                isNetworkError = result.isNetworkError,
            )
        }
    }
}

/** Presents over the app's key window rather than a new, empty one. */
private class KeyWindowPresentationContextProvider :
    NSObject(), ASWebAuthenticationPresentationContextProvidingProtocol {
    override fun presentationAnchorForWebAuthenticationSession(
        session: ASWebAuthenticationSession,
    ): ASPresentationAnchor {
        val scenes = UIApplication.sharedApplication.connectedScenes.filterIsInstance<UIWindowScene>()
        val scene = scenes.firstOrNull { it.activationState == UISceneActivationStateForegroundActive }
            ?: scenes.firstOrNull()
        val windows = scene?.windows.orEmpty().filterIsInstance<UIWindow>()
        return windows.firstOrNull { it.isKeyWindow() } ?: windows.firstOrNull() ?: ASPresentationAnchor()
    }
}
