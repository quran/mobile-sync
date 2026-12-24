package com.quran.shared.auth.model

import kotlinx.io.IOException
import org.publicvalue.multiplatform.oidc.OpenIdConnectException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthenticationExceptionTest {

    @Test
    fun `authentication cancelled maps to AuthenticationCancelledException without platform error`() {
        val result = OpenIdConnectException.AuthenticationCancelled().asAuthenticationException()

        val cancelled = assertIs<AuthenticationCancelledException>(result)
        assertNull(cancelled.platformError)
    }

    @Test
    fun `non-network platform authentication cause maps to AuthenticationFailedException with metadata`() {
        val platformError = PlatformAuthenticationError(
            domain = "com.apple.AuthenticationServices.WebAuthenticationSession",
            code = 2L,
            reason = "presentationContextNotProvided"
        )
        val cause = PlatformAuthenticationCauseException(platformError = platformError, isNetworkError = false)
        val oidcError = OpenIdConnectException.AuthenticationFailure(
            message = cause.message ?: "Web authentication session failed",
            cause = cause
        )

        val result = oidcError.asAuthenticationException()

        val failed = assertIs<AuthenticationFailedException>(result)
        assertEquals(platformError, failed.platformError)
        assertTrue("domain=com.apple.AuthenticationServices.WebAuthenticationSession" in failed.message.orEmpty())
        assertTrue("code=2" in failed.message.orEmpty())
        assertTrue("reason=presentationContextNotProvided" in failed.message.orEmpty())
    }

    @Test
    fun `network platform authentication cause maps to AuthenticationNetworkException with metadata`() {
        val platformError = PlatformAuthenticationError(
            domain = "NSURLErrorDomain",
            code = -1009L,
            reason = null
        )
        val cause = PlatformAuthenticationCauseException(platformError = platformError, isNetworkError = true)
        val oidcError = OpenIdConnectException.AuthenticationFailure(
            message = cause.message ?: "Web authentication session failed",
            cause = cause
        )

        val result = oidcError.asAuthenticationException()

        val network = assertIs<AuthenticationNetworkException>(result)
        assertEquals(platformError, network.platformError)
        assertEquals("Web authentication session failed (domain=NSURLErrorDomain, code=-1009)", network.message)
    }

    @Test
    fun `one-argument constructors remain backward compatible and preserve platform error from cause`() {
        val plainFailure = AuthenticationFailedException(IllegalStateException("invalid grant"))
        assertNull(plainFailure.platformError)
        assertEquals("invalid grant", plainFailure.message)

        val plainNetwork = AuthenticationNetworkException(IOException("offline"))
        assertNull(plainNetwork.platformError)
        assertEquals("offline", plainNetwork.message)

        val platformError = PlatformAuthenticationError(
            domain = "com.apple.AuthenticationServices.WebAuthenticationSession",
            code = 3L,
            reason = "presentationContextInvalid"
        )
        val wrappedFailure = AuthenticationFailedException(
            OpenIdConnectException.AuthenticationFailure(
                message = "Web authentication session failed (${platformError.formatSummary()})",
                cause = PlatformAuthenticationCauseException(platformError)
            )
        )
        assertEquals(platformError, wrappedFailure.platformError)
    }

    @Test
    fun `sanitizePlatformErrorDomain preserves standard Apple domains and rejects PII or URLs`() {
        assertEquals(
            "com.apple.AuthenticationServices.WebAuthenticationSession",
            sanitizePlatformErrorDomain("com.apple.AuthenticationServices.WebAuthenticationSession")
        )
        assertEquals("NSURLErrorDomain", sanitizePlatformErrorDomain("NSURLErrorDomain"))
        assertEquals("com.apple.SafariServices.Authentication", sanitizePlatformErrorDomain("com.apple.SafariServices.Authentication"))
        assertEquals("kCFErrorDomainCFNetwork", sanitizePlatformErrorDomain("kCFErrorDomainCFNetwork"))
        assertEquals(UNKNOWN_ERROR_DOMAIN, sanitizePlatformErrorDomain(null))
        assertEquals(UNKNOWN_ERROR_DOMAIN, sanitizePlatformErrorDomain(""))
        assertEquals(UNKNOWN_ERROR_DOMAIN, sanitizePlatformErrorDomain("   "))
        assertEquals(UNKNOWN_ERROR_DOMAIN, sanitizePlatformErrorDomain("https://auth.quran.com/callback?code=secret"))
        assertEquals(UNKNOWN_ERROR_DOMAIN, sanitizePlatformErrorDomain("user@example.com"))
        assertEquals(UNKNOWN_ERROR_DOMAIN, sanitizePlatformErrorDomain("domain with spaces"))
        assertEquals(UNKNOWN_ERROR_DOMAIN, sanitizePlatformErrorDomain("a".repeat(200)))
    }
}
