package com.quran.shared.auth.repository

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import co.touchlab.kermit.StaticConfig
import com.quran.shared.auth.di.AuthFlowFactoryProvider
import com.quran.shared.auth.model.AuthState
import com.quran.shared.auth.model.AuthenticationCancelledException
import com.quran.shared.auth.model.AuthenticationFailedException
import com.quran.shared.auth.model.AuthenticationNetworkException
import com.quran.shared.auth.model.PlatformAuthenticationCauseException
import com.quran.shared.auth.model.PlatformAuthenticationError
import com.quran.shared.auth.persistence.AuthStorage
import com.quran.shared.auth.service.AuthService
import com.russhwolf.settings.MapSettings
import com.russhwolf.settings.coroutines.toSuspendSettings
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.URLBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.publicvalue.multiplatform.oidc.OpenIdConnectClient
import org.publicvalue.multiplatform.oidc.OpenIdConnectException
import org.publicvalue.multiplatform.oidc.flows.CodeAuthFlow
import org.publicvalue.multiplatform.oidc.flows.CodeAuthFlowFactory
import org.publicvalue.multiplatform.oidc.flows.EndSessionFlow
import org.publicvalue.multiplatform.oidc.types.AuthCodeRequest
import org.publicvalue.multiplatform.oidc.types.remote.AccessTokenResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A login the user cancelled logs at info, a cancelled login logs nothing; a real failure logs at error. */
class OidcAuthRepositoryLoginLoggingTest {
    private data class Entry(val severity: Severity, val message: String, val throwable: Throwable?)

    private val entries = mutableListOf<Entry>()
    private val logger = Logger(
        StaticConfig(
            minSeverity = Severity.Verbose,
            logWriterList = listOf(
                object : LogWriter() {
                    override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                        entries += Entry(severity, message, throwable)
                    }
                }
            )
        ),
        "OidcAuthRepository"
    )

    @Test
    fun `a login the user cancelled at the system prompt logs at info`() = runTest(UnconfinedTestDispatcher()) {
        useAuthFlow { throw OpenIdConnectException.AuthenticationCancelled() }

        assertFailsWith<OpenIdConnectException.AuthenticationCancelled> { repository().login(uiLocales = emptyList()) }

        assertTrue(entries.none { it.severity >= Severity.Warn }, "no warning or error: $entries")
        val loginEnd = entries.single { it.message == "Login ended without a session: AuthenticationCancelled" }
        assertEquals(Severity.Info, loginEnd.severity)
        assertNull(loginEnd.throwable)
    }

    @Test
    fun `a login failure logs only the failure type even when its message contains a secret`() = runTest(UnconfinedTestDispatcher()) {
        val failure = OpenIdConnectException.AuthenticationFailure("private provider message")
        useAuthFlow { throw failure }

        assertFailsWith<OpenIdConnectException.AuthenticationFailure> { repository().login(uiLocales = emptyList()) }

        val loginFailure = entries.single { it.message.startsWith("Login failed:") }
        assertEquals(Severity.Error, loginFailure.severity)
        assertNull(loginFailure.throwable)
        assertEquals("Login failed: AuthenticationFailure", loginFailure.message)
    }

    @Test
    fun `a login cancelled while the browser is open ends as cancellation without an error`() =
        runTest(UnconfinedTestDispatcher()) {
            val browserOpened = CompletableDeferred<Unit>()
            useAuthFlow {
                browserOpened.complete(Unit)
                browserUntilCancelled()
            }
            val repository = repository()
            var loginEnd: Throwable? = null
            val login = launch {
                try {
                    repository.login(uiLocales = emptyList())
                } catch (e: Throwable) {
                    loginEnd = e
                    throw e
                }
            }

            browserOpened.await()
            login.cancelAndJoin()

            assertIs<CancellationException>(loginEnd)
            assertTrue(entries.none { it.severity >= Severity.Warn }, "no warning or error: $entries")
        }

    @Test
    fun `a failure carrying a cancellation while the login still runs logs at error`() =
        runTest(UnconfinedTestDispatcher()) {
            val failure = OpenIdConnectException.TechnicalFailure("secret", CancellationException("secret"))
            useAuthFlow { throw failure }

            assertFailsWith<OpenIdConnectException.TechnicalFailure> { repository().login(uiLocales = emptyList()) }

            val loginFailure = entries.single { it.message.startsWith("Login failed:") }
            assertEquals(Severity.Error, loginFailure.severity)
            assertNull(loginFailure.throwable)
            assertEquals("Login failed: TechnicalFailure", loginFailure.message)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a login failure with structured platform error logs non-PII domain and code without secrets`() =
        runTest(UnconfinedTestDispatcher()) {
            val platformError = PlatformAuthenticationError(
                domain = "com.apple.AuthenticationServices.WebAuthenticationSession",
                code = 3L,
                reason = "presentationContextInvalid"
            )
            val failure = OpenIdConnectException.AuthenticationFailure(
                message = "private-callback=https://auth.quran.com/callback?code=secret&email=user@example.com",
                cause = PlatformAuthenticationCauseException(platformError = platformError, isNetworkError = false)
            )
            useAuthFlow { throw failure }

            assertFailsWith<OpenIdConnectException.AuthenticationFailure> { repository().login(uiLocales = emptyList()) }

            val loginFailure = entries.single { it.message.startsWith("Login failed:") }
            assertEquals(Severity.Error, loginFailure.severity)
            assertNull(loginFailure.throwable)
            assertEquals(
                "Login failed: AuthenticationFailure (domain=com.apple.AuthenticationServices.WebAuthenticationSession, code=3, reason=presentationContextInvalid)",
                loginFailure.message
            )
            assertFalse("secret" in loginFailure.message)
            assertFalse("user@example.com" in loginFailure.message)
            assertFalse("callback" in loginFailure.message)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `AuthService distinguishes user cancel from real platform session errors`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            // 1. User cancellation stays AuthenticationCancelledException and AuthState.Idle
            useAuthFlow { throw OpenIdConnectException.AuthenticationCancelled() }
            val cancelService = AuthService(repository())
            advanceUntilIdle()
            assertFailsWith<AuthenticationCancelledException> { cancelService.login() }
            assertIs<AuthState.Idle>(cancelService.authState.value)
            cancelService.clearAndJoin()

            // 2. Presentation context error becomes AuthenticationFailedException and AuthState.Error
            val presentationError = PlatformAuthenticationError(
                domain = "com.apple.AuthenticationServices.WebAuthenticationSession",
                code = 2L,
                reason = "presentationContextNotProvided"
            )
            useAuthFlow {
                val cause = PlatformAuthenticationCauseException(presentationError, isNetworkError = false)
                throw OpenIdConnectException.AuthenticationFailure(cause.message!!, cause)
            }
            val failedService = AuthService(repository())
            advanceUntilIdle()
            val failed = assertFailsWith<AuthenticationFailedException> { failedService.login() }
            assertEquals(presentationError, failed.platformError)
            assertIs<AuthState.Error>(failedService.authState.value)
            failedService.clearAndJoin()

            // 3. NSURLErrorDomain becomes AuthenticationNetworkException and AuthState.Error
            val networkError = PlatformAuthenticationError(
                domain = "NSURLErrorDomain",
                code = -1009L,
                reason = null
            )
            useAuthFlow {
                val cause = PlatformAuthenticationCauseException(networkError, isNetworkError = true)
                throw OpenIdConnectException.AuthenticationFailure(cause.message!!, cause)
            }
            val networkService = AuthService(repository())
            advanceUntilIdle()
            val network = assertFailsWith<AuthenticationNetworkException> { networkService.login() }
            assertEquals(networkError, network.platformError)
            assertIs<AuthState.Error>(networkService.authState.value)
            networkService.clearAndJoin()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun repository(): OidcAuthRepository =
        oidcRepository(
            storage = AuthStorage(
                tokenStore = RecordingTokenStore(),
                settings = MapSettings().toSuspendSettings(),
                json = Json { ignoreUnknownKeys = true }
            ),
            logger = logger
        )

    private fun useAuthFlow(getAccessToken: suspend () -> AccessTokenResponse) {
        AuthFlowFactoryProvider.initialize(
            object : CodeAuthFlowFactory {
                override fun createAuthFlow(client: OpenIdConnectClient): CodeAuthFlow = ScriptedAuthFlow(getAccessToken)

                override fun createEndSessionFlow(client: OpenIdConnectClient): EndSessionFlow =
                    throw UnsupportedOperationException("Not needed for this test")
            }
        )
    }

}

/** The platform's browser prompt, answering with [result]. */
internal class ScriptedAuthFlow(
    private val result: suspend () -> AccessTokenResponse
) : CodeAuthFlow {
    override suspend fun getAccessToken(
        configureAuthUrl: (URLBuilder.() -> Unit)?,
        configureTokenExchange: (HttpRequestBuilder.() -> Unit)?
    ): AccessTokenResponse = result()

    override suspend fun startLogin(configureAuthUrl: (URLBuilder.() -> Unit)?): AuthCodeRequest =
        throw UnsupportedOperationException("Not needed for this test")

    override suspend fun canContinueLogin(): Boolean = false

    override suspend fun continueLogin(
        configureTokenExchange: (HttpRequestBuilder.() -> Unit)?
    ): AccessTokenResponse = throw UnsupportedOperationException("Not needed for this test")
}

/**
 * The iOS browser prompt left open until its caller is cancelled. The OIDC library's wrapExceptions reports that
 * cancellation as a TechnicalFailure wrapping the caller's JobCancellationException.
 */
internal suspend fun browserUntilCancelled(): Nothing =
    try {
        awaitCancellation()
    } catch (e: CancellationException) {
        throw OpenIdConnectException.TechnicalFailure(e.message ?: "Unknown error", e)
    }
