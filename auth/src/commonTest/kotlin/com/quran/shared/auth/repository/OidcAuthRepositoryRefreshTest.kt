package com.quran.shared.auth.repository

import com.quran.shared.auth.persistence.AuthStorage
import com.russhwolf.settings.MapSettings
import com.russhwolf.settings.coroutines.toSuspendSettings
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import org.publicvalue.multiplatform.oidc.OpenIdConnectException
import org.publicvalue.multiplatform.oidc.types.remote.AccessTokenResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Forced refresh after a 401 and which refresh failures keep the session. */
@OptIn(ExperimentalCoroutinesApi::class)
class OidcAuthRepositoryRefreshTest {

    @Test
    fun `a forced refresh replaces a token that has not expired locally`() = runTest(UnconfinedTestDispatcher()) {
        val storage = committedSession(expiresAt = Long.MAX_VALUE)
        val repository = oidcRepository(storage, refreshingClient(failure = null))

        assertTrue(repository.refreshTokensIfNeeded(), "valid locally: no refresh")
        assertEquals("old-access-token", repository.getAccessToken())

        assertTrue(repository.forceRefreshTokens())
        assertEquals("fresh-access-token", repository.getAccessToken())
    }

    @Test
    fun `a refresh that fails on the network keeps the session`() = runTest(UnconfinedTestDispatcher()) {
        val storage = committedSession(expiresAt = 0)
        val failure = OpenIdConnectException.TechnicalFailure("offline", IOException("offline"))
        val repository = oidcRepository(storage, refreshingClient(failure))

        assertFailsWith<OpenIdConnectException.TechnicalFailure> { repository.refreshTokensIfNeeded() }

        assertEquals("old-access-token", repository.getAccessToken(), "the session is kept")
        assertTrue(repository.isLoggedIn())
    }

    @Test
    fun `Ktor timeouts are transient directly and under a cancelled request wrapped by OIDC`() {
        val timeouts = listOf(
            HttpRequestTimeoutException("https://example.com/token", 30_000),
            ConnectTimeoutException("connect"),
            SocketTimeoutException("read")
        )
        for (timeout in timeouts) {
            assertTrue(timeout.isTransientRefreshFailure(), timeout.message)
            val cancelled = CancellationException("request cancelled", timeout)
            val failure = OpenIdConnectException.TechnicalFailure("request failed", cancelled)
            assertTrue(failure.isTransientRefreshFailure(), timeout.message)
        }
    }

    @Test
    fun `a coroutine timeout wrapped by OIDC keeps the session`() = runTest(UnconfinedTestDispatcher()) {
        val storage = committedSession(expiresAt = 0)
        val client = libraryOidcClient { withTimeout(0) { awaitCancellation() } }
        val repository = oidcRepository(storage, client)

        val failure = assertFailsWith<OpenIdConnectException.TechnicalFailure> { repository.refreshTokensIfNeeded() }

        assertIs<TimeoutCancellationException>(failure.cause)
        assertEquals("old-access-token", repository.getAccessToken())
    }

    @Test
    fun `ordinary cancellation is not a timeout`() {
        val failure = OpenIdConnectException.TechnicalFailure("cancelled", CancellationException("cancelled"))
        assertFalse(failure.isTransientRefreshFailure())
    }

    /** TechnicalFailure wraps any error, not only network ones: a bad response body is not transient. */
    @Test
    fun `a refresh that fails for a technical reason other than the network ends the session`() = runTest(UnconfinedTestDispatcher()) {
        val storage = committedSession(expiresAt = 0)
        val failure = OpenIdConnectException.TechnicalFailure("unreadable", IllegalStateException("unexpected body"))
        val repository = oidcRepository(storage, refreshingClient(failure))

        assertFalse(repository.refreshTokensIfNeeded())

        assertNull(repository.getAccessToken())
    }

    @Test
    fun `a class name containing Timeout does not make a failure transient`() {
        val failure = OpenIdConnectException.TechnicalFailure("invalid configuration", InvalidTimeoutConfiguration())
        assertFalse(failure.isTransientRefreshFailure())
    }

    private class InvalidTimeoutConfiguration : Exception()

    @Test
    fun `transient HTTP errors during refresh keep the session`() = runTest(UnconfinedTestDispatcher()) {
        val statuses = listOf(
            HttpStatusCode.RequestTimeout,
            HttpStatusCode.TooManyRequests,
            HttpStatusCode.ServiceUnavailable
        )
        for (status in statuses) {
            val storage = committedSession(expiresAt = Long.MAX_VALUE)
            val failure = OpenIdConnectException.UnsuccessfulTokenRequest(
                "unavailable", status, null, IllegalStateException(status.description)
            )
            val repository = oidcRepository(storage, refreshingClient(failure))

            assertFailsWith<OpenIdConnectException.UnsuccessfulTokenRequest> { repository.forceRefreshTokens() }

            assertEquals("old-access-token", repository.getAccessToken(), status.description)
        }
    }

    @Test
    fun `a refused refresh token ends the session`() = runTest(UnconfinedTestDispatcher()) {
        val storage = committedSession(expiresAt = Long.MAX_VALUE)
        val failure = OpenIdConnectException.UnsuccessfulTokenRequest(
            "invalid_grant", HttpStatusCode.BadRequest, null, IllegalStateException("400")
        )
        val repository = oidcRepository(storage, refreshingClient(failure))

        assertFalse(repository.forceRefreshTokens())

        assertNull(repository.getAccessToken())
        assertFalse(repository.isLoggedIn())
    }

    private suspend fun committedSession(expiresAt: Long): AuthStorage {
        val settings = MapSettings().toSuspendSettings()
        val storage = AuthStorage(
            tokenStore = RecordingTokenStore(
                accessToken = "old-access-token",
                refreshToken = "old-refresh-token",
                idToken = "old-id-token"
            ),
            settings = settings,
            json = Json { ignoreUnknownKeys = true }
        )
        storage.storeSessionGeneration(1)
        storage.storeCommittedTokenGeneration(1)
        settings.putLong("token_expiration", expiresAt)
        return storage
    }

    private fun refreshingClient(failure: Exception?) = BlockingRefreshOidcClient(
        refreshResponse = AccessTokenResponse(
            access_token = "fresh-access-token",
            token_type = "Bearer",
            expires_in = 3600,
            refresh_token = "fresh-refresh-token"
        ),
        refreshFailure = failure
    ).also { it.refreshCanFinish.complete(Unit) }
}
