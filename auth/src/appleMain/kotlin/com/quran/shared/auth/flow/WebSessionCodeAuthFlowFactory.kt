package com.quran.shared.auth.flow

import com.quran.shared.auth.model.PlatformAuthenticationCauseException
import kotlinx.coroutines.runBlocking
import org.publicvalue.multiplatform.oidc.OpenIdConnectClient
import org.publicvalue.multiplatform.oidc.OpenIdConnectException
import org.publicvalue.multiplatform.oidc.flows.CodeAuthFlow
import org.publicvalue.multiplatform.oidc.flows.CodeAuthFlowFactory
import org.publicvalue.multiplatform.oidc.flows.EndSessionFlow
import org.publicvalue.multiplatform.oidc.flows.PreferencesCodeAuthFlow
import org.publicvalue.multiplatform.oidc.flows.PreferencesEndSessionFlow
import org.publicvalue.multiplatform.oidc.preferences.PREFERENCES_FILENAME
import org.publicvalue.multiplatform.oidc.preferences.PreferencesFactory
import org.publicvalue.multiplatform.oidc.types.AuthCodeRequest
import org.publicvalue.multiplatform.oidc.types.EndSessionRequest
import org.publicvalue.multiplatform.oidc.wrapExceptions

/**
 * Replaces the OIDC library's `IosCodeAuthFlowFactory`, which neither retains its `ASWebAuthenticationSession` (the
 * app crashes when the sheet closes) nor anchors it to the app's window. Same preferences file as the library.
 */
internal class WebSessionCodeAuthFlowFactory : CodeAuthFlowFactory {
    private val preferences by lazy { runBlocking { PreferencesFactory().getOrCreate(PREFERENCES_FILENAME) } }

    override fun createAuthFlow(client: OpenIdConnectClient): CodeAuthFlow =
        object : PreferencesCodeAuthFlow(client, preferences) {
            override suspend fun startLoginFlow(request: AuthCodeRequest) = wrapExceptions {
                val redirectUrl = request.url.parameters["redirect_uri"].orEmpty()
                handleWebAuthenticationSessionOutcome(
                    outcome = startWebAuthenticationSession(request.url, redirectUrl, preferences),
                )
            }
        }

    override fun createEndSessionFlow(client: OpenIdConnectClient): EndSessionFlow =
        object : PreferencesEndSessionFlow(client, preferences) {
            override suspend fun startLogoutFlow(request: EndSessionRequest) = wrapExceptions {
                val redirectUrl = request.url.parameters["post_logout_redirect_uri"].orEmpty()
                handleWebAuthenticationSessionOutcome(
                    outcome = startWebAuthenticationSession(request.url, redirectUrl, preferences),
                    cancelledMessage = "Logout Cancelled",
                )
            }
        }
}

internal fun handleWebAuthenticationSessionOutcome(
    outcome: WebAuthenticationSessionOutcome,
    cancelledMessage: String? = null,
) {
    when (outcome) {
        WebAuthenticationSessionOutcome.Completed -> Unit
        WebAuthenticationSessionOutcome.Cancelled -> {
            if (cancelledMessage != null) {
                throw OpenIdConnectException.AuthenticationCancelled(cancelledMessage)
            } else {
                throw OpenIdConnectException.AuthenticationCancelled()
            }
        }
        is WebAuthenticationSessionOutcome.Failed -> {
            throw outcome.toAuthenticationFailure()
        }
    }
}

internal fun WebAuthenticationSessionOutcome.Failed.toAuthenticationFailure():
    OpenIdConnectException.AuthenticationFailure {
    val cause = PlatformAuthenticationCauseException(
        platformError = error,
        isNetworkError = isNetworkError,
    )
    return OpenIdConnectException.AuthenticationFailure(
        message = cause.message ?: "Web authentication session failed",
        cause = cause,
    )
}
