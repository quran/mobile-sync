package com.quran.shared.auth.flow

import com.quran.shared.auth.model.AuthenticationCancelledException
import com.quran.shared.auth.model.AuthenticationFailedException
import com.quran.shared.auth.model.AuthenticationNetworkException
import com.quran.shared.auth.model.PlatformAuthenticationError
import com.quran.shared.auth.model.UNKNOWN_ERROR_DOMAIN
import com.quran.shared.auth.model.asAuthenticationException
import org.publicvalue.multiplatform.oidc.OpenIdConnectException
import platform.AuthenticationServices.ASWebAuthenticationSessionErrorCodeCanceledLogin
import platform.AuthenticationServices.ASWebAuthenticationSessionErrorCodePresentationContextInvalid
import platform.AuthenticationServices.ASWebAuthenticationSessionErrorCodePresentationContextNotProvided
import platform.AuthenticationServices.ASWebAuthenticationSessionErrorDomain
import platform.Foundation.NSError
import platform.Foundation.NSErrorFailingURLStringKey
import platform.Foundation.NSLocalizedDescriptionKey
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorDomain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebAuthenticationSessionTest {

    private val webAuthDomain: String
        get() = ASWebAuthenticationSessionErrorDomain ?: DEFAULT_WEB_AUTH_SESSION_ERROR_DOMAIN

    @Test
    fun `valid callback URL without error classifies as Callback`() {
        val callback = requireNotNull(NSURL.URLWithString("com.quran.oauth://callback?code=abc&state=xyz"))

        val result = classifyWebAuthenticationSessionResult(callbackUrl = callback, error = null)

        val success = assertIs<WebAuthenticationSessionResult.Callback>(result)
        assertEquals(callback, success.url)
    }

    @Test
    fun `ASWebAuthenticationSessionErrorCodeCanceledLogin classifies as Cancelled`() {
        val error = NSError(
            domain = webAuthDomain,
            code = ASWebAuthenticationSessionErrorCodeCanceledLogin,
            userInfo = null
        )

        val result = classifyWebAuthenticationSessionResult(callbackUrl = null, error = error)

        assertIs<WebAuthenticationSessionResult.Cancelled>(result)

        val oidcCancel = assertFailsWith<OpenIdConnectException.AuthenticationCancelled> {
            handleWebAuthenticationSessionOutcome(WebAuthenticationSessionOutcome.Cancelled)
        }
        assertIs<AuthenticationCancelledException>(oidcCancel.asAuthenticationException())

        val logoutCancel = assertFailsWith<OpenIdConnectException.AuthenticationCancelled> {
            handleWebAuthenticationSessionOutcome(
                WebAuthenticationSessionOutcome.Cancelled,
                cancelledMessage = "Logout Cancelled"
            )
        }
        assertEquals("Logout Cancelled", logoutCancel.message)
    }

    @Test
    fun `presentationContextNotProvided classifies as non-cancel Failed with structured metadata`() {
        val error = NSError(
            domain = webAuthDomain,
            code = ASWebAuthenticationSessionErrorCodePresentationContextNotProvided,
            userInfo = null
        )

        val result = classifyWebAuthenticationSessionResult(callbackUrl = null, error = error)

        val failed = assertIs<WebAuthenticationSessionResult.Failed>(result)
        assertFalse(failed.isNetworkError)
        assertEquals(
            PlatformAuthenticationError(
                domain = webAuthDomain,
                code = 2L,
                reason = REASON_PRESENTATION_CONTEXT_NOT_PROVIDED
            ),
            failed.error
        )

        val oidcFailure = assertFailsWith<OpenIdConnectException.AuthenticationFailure> {
            handleWebAuthenticationSessionOutcome(
                WebAuthenticationSessionOutcome.Failed(failed.error, failed.isNetworkError)
            )
        }
        val authError = assertIs<AuthenticationFailedException>(oidcFailure.asAuthenticationException())
        assertEquals(failed.error, authError.platformError)
    }

    @Test
    fun `presentationContextInvalid classifies as non-cancel Failed with structured metadata`() {
        val error = NSError(
            domain = webAuthDomain,
            code = ASWebAuthenticationSessionErrorCodePresentationContextInvalid,
            userInfo = null
        )

        val result = classifyWebAuthenticationSessionResult(callbackUrl = null, error = error)

        val failed = assertIs<WebAuthenticationSessionResult.Failed>(result)
        assertFalse(failed.isNetworkError)
        assertEquals(
            PlatformAuthenticationError(
                domain = webAuthDomain,
                code = 3L,
                reason = REASON_PRESENTATION_CONTEXT_INVALID
            ),
            failed.error
        )

        val oidcFailure = assertFailsWith<OpenIdConnectException.AuthenticationFailure> {
            handleWebAuthenticationSessionOutcome(
                WebAuthenticationSessionOutcome.Failed(failed.error, failed.isNetworkError)
            )
        }
        val authError = assertIs<AuthenticationFailedException>(oidcFailure.asAuthenticationException())
        assertEquals(failed.error, authError.platformError)
    }

    @Test
    fun `NSURLErrorDomain classifies as network failure and strips all PII from NSError userInfo`() {
        val urlErrorDomain = NSURLErrorDomain ?: "NSURLErrorDomain"
        val secretUrl = "https://auth.quran.com/callback?code=secret-auth-code&state=secret-state&email=user@example.com&token=secret-tok"
        val error = NSError(
            domain = urlErrorDomain,
            code = -1009,
            userInfo = mapOf(
                NSLocalizedDescriptionKey to "Failed loading $secretUrl for user@example.com",
                NSErrorFailingURLStringKey to secretUrl
            )
        )

        val result = classifyWebAuthenticationSessionResult(callbackUrl = null, error = error)

        val failed = assertIs<WebAuthenticationSessionResult.Failed>(result)
        assertTrue(failed.isNetworkError)
        assertEquals(
            PlatformAuthenticationError(
                domain = urlErrorDomain,
                code = -1009L,
                reason = null
            ),
            failed.error
        )

        val oidcFailure = assertFailsWith<OpenIdConnectException.AuthenticationFailure> {
            handleWebAuthenticationSessionOutcome(
                WebAuthenticationSessionOutcome.Failed(failed.error, failed.isNetworkError)
            )
        }
        val authError = assertIs<AuthenticationNetworkException>(oidcFailure.asAuthenticationException())
        assertEquals(failed.error, authError.platformError)

        val combinedText = listOfNotNull(
            failed.error.formatSummary(),
            oidcFailure.message,
            authError.message
        ).joinToString(" | ")
        listOf("secret-auth-code", "secret-state", "user@example.com", "secret-tok", "callback", "https://").forEach { pii ->
            assertFalse(pii in combinedText, "Found PII '$pii' in: $combinedText")
        }
    }

    @Test
    fun `non-standard Safari error domain preserves safe domain and code`() {
        val error = NSError(
            domain = "com.apple.SafariServices.Authentication",
            code = 42,
            userInfo = mapOf(NSLocalizedDescriptionKey to "Private safari description with token=abc123")
        )

        val result = classifyWebAuthenticationSessionResult(callbackUrl = null, error = error)

        val failed = assertIs<WebAuthenticationSessionResult.Failed>(result)
        assertFalse(failed.isNetworkError)
        assertEquals("com.apple.SafariServices.Authentication", failed.error.domain)
        assertEquals(42L, failed.error.code)
        assertNull(failed.error.reason)
        assertFalse("abc123" in failed.error.formatSummary())
    }

    @Test
    fun `malformed or URL-like error domain is sanitized to unknown`() {
        val error = NSError(
            domain = "https://auth.quran.com/callback?code=secret",
            code = 7,
            userInfo = null
        )

        val result = classifyWebAuthenticationSessionResult(callbackUrl = null, error = error)

        val failed = assertIs<WebAuthenticationSessionResult.Failed>(result)
        assertEquals(UNKNOWN_ERROR_DOMAIN, failed.error.domain)
        assertEquals(7L, failed.error.code)
        assertFalse("secret" in failed.error.formatSummary())
        assertFalse("https://" in failed.error.formatSummary())
    }

    @Test
    fun `null callback URL and null error does not misclassify as user cancellation`() {
        val result = classifyWebAuthenticationSessionResult(callbackUrl = null, error = null)

        val failed = assertIs<WebAuthenticationSessionResult.Failed>(result)
        assertFalse(failed.isNetworkError)
        assertEquals(webAuthDomain, failed.error.domain)
        assertNull(failed.error.code)
        assertEquals(REASON_MISSING_CALLBACK_AND_ERROR, failed.error.reason)
    }

    @Test
    fun `non-null error takes precedence even if callbackUrl is also present`() {
        val callback = requireNotNull(NSURL.URLWithString("com.quran.oauth://callback?code=abc"))
        val error = NSError(
            domain = webAuthDomain,
            code = ASWebAuthenticationSessionErrorCodePresentationContextInvalid,
            userInfo = null
        )

        val result = classifyWebAuthenticationSessionResult(callbackUrl = callback, error = error)

        val failed = assertIs<WebAuthenticationSessionResult.Failed>(result)
        assertEquals(3L, failed.error.code)
        assertEquals(REASON_PRESENTATION_CONTEXT_INVALID, failed.error.reason)
    }
}
