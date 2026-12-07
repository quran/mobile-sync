package com.quran.shared.auth.flow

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
                if (!startWebAuthenticationSession(request.url, redirectUrl, preferences)) {
                    throw OpenIdConnectException.AuthenticationCancelled()
                }
            }
        }

    override fun createEndSessionFlow(client: OpenIdConnectClient): EndSessionFlow =
        object : PreferencesEndSessionFlow(client, preferences) {
            override suspend fun startLogoutFlow(request: EndSessionRequest) = wrapExceptions {
                val redirectUrl = request.url.parameters["post_logout_redirect_uri"].orEmpty()
                if (!startWebAuthenticationSession(request.url, redirectUrl, preferences)) {
                    throw OpenIdConnectException.AuthenticationCancelled("Logout Cancelled")
                }
            }
        }
}
