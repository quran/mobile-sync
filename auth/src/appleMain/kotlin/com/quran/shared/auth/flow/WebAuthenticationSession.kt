package com.quran.shared.auth.flow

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
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UISceneActivationStateForegroundActive
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.darwin.NSObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private class RetainedSession(
    val session: ASWebAuthenticationSession,
    val presentationContextProvider: KeyWindowPresentationContextProvider,
)

/**
 * The last started session with its presentation context provider (which the session holds only weakly), kept until
 * the next session that starts replaces it. It is not cleared in the completion handler: releasing the last reference
 * to an `ASWebAuthenticationSession` after its completion runs but before the sheet's dismissal animation ends
 * over-releases inside UIKit and crashes (FB12132525; the same fix as Auth0.swift#904). Main thread only.
 */
private var currentSession: RetainedSession? = null

/**
 * Opens [requestUrl] in an `ASWebAuthenticationSession` and waits for the redirect to [redirectUrl]'s scheme, which
 * is stored in [preferences] as the response URI, as the OIDC library's iOS flow does.
 *
 * @return false when the user closed the sheet without being redirected back.
 */
internal suspend fun startWebAuthenticationSession(
    requestUrl: Url,
    redirectUrl: String,
    preferences: Preferences,
): Boolean {
    val responseUrl = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine<NSURL?> { continuation ->
            val url = NSURL.URLWithString(requestUrl.toString())
            if (url == null) {
                continuation.resumeWithException(OpenIdConnectException.InvalidUrl(requestUrl.toString()))
                return@suspendCancellableCoroutine
            }
            val session = ASWebAuthenticationSession(
                uRL = url,
                callbackURLScheme = Url(redirectUrl).protocol.name,
                completionHandler = { callbackUrl, _ ->
                    // The session may call back more than once (kalinjul/kotlin-multiplatform-oidc#89).
                    if (continuation.isActive) continuation.resume(callbackUrl)
                },
            )
            val presentationContextProvider = KeyWindowPresentationContextProvider()
            session.presentationContextProvider = presentationContextProvider
            session.prefersEphemeralWebBrowserSession = false
            if (session.start()) {
                currentSession = RetainedSession(session, presentationContextProvider)
            } else if (continuation.isActive) {
                // Nothing was presented, so this session can go; the last one stays, as it may still be on screen.
                continuation.resumeWithException(
                    OpenIdConnectException.AuthenticationFailure("ASWebAuthenticationSession did not start")
                )
            }
        }
    } ?: return false
    preferences.setResponseUri(Url(responseUrl.toString()))
    return true
}

/** Presents the sheet over the app's key window rather than a new, empty window. */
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
