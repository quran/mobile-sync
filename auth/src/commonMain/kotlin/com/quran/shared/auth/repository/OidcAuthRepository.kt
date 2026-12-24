package com.quran.shared.auth.repository

import co.touchlab.kermit.Logger
import com.quran.shared.auth.di.AuthFlowFactoryProvider
import com.quran.shared.auth.model.AuthConfig
import com.quran.shared.auth.model.FetchedProfile
import com.quran.shared.auth.model.FetchedProfileWrite
import com.quran.shared.auth.model.IdTokenUser
import com.quran.shared.auth.model.ProfileFetchSession
import com.quran.shared.auth.model.TokenResponse
import com.quran.shared.auth.model.UserInfo
import com.quran.shared.auth.model.parseIdTokenUser
import com.quran.shared.auth.model.platformAuthenticationErrorOrNull
import com.quran.shared.auth.model.withProfile
import com.quran.shared.auth.persistence.AuthStorage
import com.quran.shared.auth.utils.currentTimeMillis
import com.quran.shared.di.AppScope
import com.quran.shared.logging.mobileSyncLogger
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlin.io.encoding.Base64
import kotlin.native.HiddenFromObjC
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import org.publicvalue.multiplatform.oidc.OpenIdConnectClient
import org.publicvalue.multiplatform.oidc.OpenIdConnectException
import org.publicvalue.multiplatform.oidc.types.remote.AccessTokenResponse

/**
 * AuthRepository implementation that uses the OIDC library's CodeAuthFlow.
 */
@SingleIn(AppScope::class)
@HiddenFromObjC
@Inject
class OidcAuthRepository(
    private val authConfig: AuthConfig,
    private val authStorage: AuthStorage,
    private val oidcClient: OpenIdConnectClient,
    private val logger: Logger = mobileSyncLogger("OidcAuthRepository")
) : AuthRepositoryLoginCommitCallbacks {

    private val refreshMutex = Mutex()
    private val sessionMutex = Mutex()
    private var sessionGeneration = 0L
    private var committedTokenGeneration: Long? = null
    private var tokenWriteGeneration = 0L
    private var committedTokenWriteGeneration: Long? = null

    // Safety margin to refresh tokens before they actually expire (5 minutes)
    private val REFRESH_SAFETY_MARGIN_MS = 5 * 60_000

    private val configureTokenExchange: HttpRequestBuilder.() -> Unit = {
        authConfig.clientSecret?.let { secret ->
            val auth = Base64.encode("${authConfig.clientId}:$secret".encodeToByteArray())
            header(HttpHeaders.Authorization, "Basic $auth")
        }
    }

    override suspend fun getAuthHeaders(): Map<String, String> {
        if (!refreshTokensIfNeeded()) {
            return emptyMap()
        }

        val token = getAccessToken()
        return if (token != null) {
            mapOf(
                "Authorization" to "Bearer $token",
                "x-auth-token" to token,
                "x-client-id" to authConfig.clientId
            )
        } else {
            emptyMap()
        }
    }

    override suspend fun login(uiLocales: List<String>) {
        login(uiLocales = uiLocales, onDurableCommit = {})
    }

    override suspend fun login(uiLocales: List<String>, onDurableCommit: suspend () -> Unit) {
        val uiLocalesParameter = uiLocales.map(String::trim).filter(String::isNotEmpty).joinToString(" ")
        val exchange = beginReplacementTokenExchange() ?: return
        var failure: Throwable? = null
        try {
            val authFlow = AuthFlowFactoryProvider.factory.createAuthFlow(oidcClient)
            val response = authFlow.getAccessToken(
                configureAuthUrl = {
                    // Always ask for credentials, so a sign-in after a logout never reuses the provider's browser session.
                    parameters.append("prompt", "login")
                    if (uiLocalesParameter.isNotEmpty()) {
                        parameters.append("ui_locales", uiLocalesParameter)
                    }
                },
                configureTokenExchange = configureTokenExchange
            )
            // The account comes from the ID token, so a session is stored only with a user it can sync for.
            val userInfo = when (val idTokenUser = response.id_token?.let { parseIdTokenUser(it, authConfig) }) {
                is IdTokenUser.Valid -> idTokenUser.userInfo
                is IdTokenUser.Rejected -> throw InvalidIdTokenException(idTokenUser.reason)
                null -> throw InvalidIdTokenException("the token response has no ID token")
            }
            val storedGeneration = storeTokenResponseIfGenerationCurrent(
                response = response,
                write = TokenWrite.NewSession(userInfo),
                expectedGeneration = exchange.generation
            ) ?: throw LoginSupersededException()
            withContext(NonCancellable) {
                onDurableCommit()
            }
            if (!isGenerationCurrentAndPublishable(storedGeneration)) {
                throw LoginSupersededException()
            }
        } catch (e: CancellationException) {
            failure = e
            throw e
        } catch (e: Exception) {
            // The OIDC library's wrapExceptions turns everything, cancellation included, into a TechnicalFailure, so
            // a sign-in cancelled while the browser is open ends here: it stays this coroutine's cancellation.
            try {
                currentCoroutineContext().ensureActive()
            } catch (cancellation: CancellationException) {
                failure = cancellation
                throw cancellation
            }
            failure = e
            if (e.isExpectedLoginEnd()) {
                logger.i { "Login ended without a session: ${e::class.simpleName}" }
            } else {
                // The OIDC exception and its causes can quote a callback URL or response body.
                val reason = e.safeLoginFailureReason()
                logger.e { "Login failed: $reason" }
            }
            throw e
        } finally {
            withContext(NonCancellable) {
                endTokenExchange(exchange.id, failure)
            }
        }
    }

    override suspend fun refreshTokensIfNeeded(): Boolean = refreshTokens(force = false)

    override suspend fun forceRefreshTokens(): Boolean = refreshTokens(force = true)

    /**
     * Refreshes the token when it is inside the expiry safety margin, or always when [force]d. A refused refresh
     * token ends the session; a transient failure (network, a server error) keeps it and is thrown. A refresh whose
     * caller is cancelled keeps it too and ends as that cancellation, whatever the request failed with.
     *
     * A refreshed ID token must be valid and name the session's account. Uploads go to whichever account the access
     * token belongs to, so tokens for another account would mix two accounts' data: such a response ends the session.
     * Its profile claims replace the stored user's. Without an ID token the stored user is kept.
     */
    private suspend fun refreshTokens(force: Boolean): Boolean =
        refreshMutex.withLock refreshLock@ {
            val refreshState = sessionMutex.withLock {
                persistedSessionWriteMutex.withLock {
                    refreshSessionStateFromStorageLocked()
                    if (!isCurrentSessionCommittedAndPublishableLocked()) {
                        return@refreshLock false
                    }
                    // If current time is before the safety window, no refresh needed.
                    val expirationTime = authStorage.retrieveTokenExpiration()
                    if (!force && currentTimeMillis() < expirationTime - REFRESH_SAFETY_MARGIN_MS) {
                        return@refreshLock true
                    }
                    RefreshState(
                        refreshToken = authStorage.retrieveStoredRefreshToken(),
                        generation = sessionGeneration,
                        accountId = authStorage.retrieveUserInfo()?.id
                    )
                }
            }

            val refreshToken = refreshState.refreshToken
            if (refreshToken == null) {
                logger.e { "Token refresh required but no refresh token is stored, clearing session" }
                val invalidationResult = sessionMutex.withLock {
                    invalidateLocalSessionIfPersistedGenerationCurrentLocked(refreshState.generation)
                }
                invalidationResult?.failure?.let { throw it }
                return@refreshLock false
            }

            val response = try {
                oidcClient.refreshToken(
                    refreshToken = refreshToken,
                    configure = configureTokenExchange
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The OIDC library's wrapExceptions turns everything, cancellation included, into a TechnicalFailure, so
                // a refresh whose caller was cancelled mid-request ends here: it stays this coroutine's cancellation and
                // keeps the session.
                currentCoroutineContext().ensureActive()
                if (e.isTransientRefreshFailure()) {
                    logger.w { "Token refresh failed (${e::class.simpleName}), keeping the session" }
                    throw e
                }
                logger.e { "Token refresh failed, clearing session (${e::class.simpleName})" }
                // Critical: If refresh fails, session is invalid unless logout/login already moved the session on.
                val invalidationResult = sessionMutex.withLock {
                    invalidateLocalSessionIfPersistedGenerationCurrentLocked(refreshState.generation)
                }
                invalidationResult?.failure?.let { throw it }
                return@refreshLock false
            }

            val refreshedUser = when (val idTokenUser = response.id_token?.let { parseIdTokenUser(it, authConfig) }) {
                null -> null
                is IdTokenUser.Valid -> idTokenUser.userInfo
                is IdTokenUser.Rejected ->
                    return@refreshLock endSessionForUnusableRefresh(refreshState.generation, idTokenUser.reason)
            }
            if (refreshedUser != null && refreshState.accountId != null && refreshedUser.id != refreshState.accountId) {
                return@refreshLock endSessionForUnusableRefresh(
                    refreshState.generation,
                    "the refreshed ID token names another account"
                )
            }

            val storedGeneration = storeTokenResponseIfGenerationCurrent(
                response = response,
                write = TokenWrite.Refresh(refreshedUser),
                expectedGeneration = refreshState.generation
            ) ?: return@refreshLock false
            if (!isGenerationCurrentAndPublishable(storedGeneration)) {
                return@refreshLock false
            }
            true
        }

    /** Ends the session, unless logout or login already moved it on, after a refresh whose ID token is unusable. */
    private suspend fun endSessionForUnusableRefresh(generation: Long, reason: String): Boolean {
        logger.e { "Token refresh returned an unusable ID token, clearing session: $reason" }
        val invalidationResult = sessionMutex.withLock {
            invalidateLocalSessionIfPersistedGenerationCurrentLocked(generation)
        }
        invalidationResult?.failure?.let { throw it }
        return false
    }

    /**
     * [accountId] is the stored user's id. It is null only for a session stored before the user came from the ID token;
     * a valid refreshed ID token then becomes its user.
     */
    private data class RefreshState(
        val refreshToken: String?,
        val generation: Long,
        val accountId: String?
    )

    /** How a token response is stored: as a new session, which needs its user, or as a refresh of the current one. */
    private sealed interface TokenWrite {
        data class NewSession(val user: UserInfo) : TokenWrite

        /** [user] is null when the refresh response has no ID token; the stored user is then kept. */
        data class Refresh(val user: UserInfo?) : TokenWrite
    }

    private data class TokenExchange(
        val id: Long,
        val generation: Long
    )

    private data class ActiveTokenExchange(
        val generation: Long,
        val completion: CompletableDeferred<Unit>,
        var committedGeneration: Long? = null
    )

    private data class SessionInvalidationResult(
        val generation: Long,
        val failure: Exception?
    )

    private class LoginSupersededException : IllegalStateException("Login was superseded by a newer session lifecycle change")

    private class InvalidIdTokenException(val reason: String) : IllegalStateException("Sign-in failed: $reason")

    /**
     * A login the user cancelled at the system prompt, or one a newer session change superseded, is not a fault.
     * Hosts forward warnings and errors to crash reporting, so it logs at info without the throwable.
     */
    private fun Exception.isExpectedLoginEnd(): Boolean =
        this is OpenIdConnectException.AuthenticationCancelled || this is LoginSupersededException

    private fun Exception.safeLoginFailureReason(): String {
        if (this is InvalidIdTokenException) return reason
        val typeName = this::class.simpleName ?: "Exception"
        val platformError = platformAuthenticationErrorOrNull()
        return if (platformError != null) {
            "$typeName (${platformError.formatSummary()})"
        } else {
            typeName
        }
    }

    /** Starts a token exchange, or waits on the one already running and returns null. */
    private suspend fun beginReplacementTokenExchange(): TokenExchange? {
        var activeExchange: ActiveTokenExchange? = null
        val exchange = tokenExchangeMutex.withLock tokenLock@ {
            sessionMutex.withLock {
                persistedSessionWriteMutex.withLock {
                    refreshSessionStateFromStorageLocked()
                    removeActiveTokenExchangesMatching { exchange ->
                        exchange.completion.isCompleted
                    }
                    activeExchange = activeTokenExchanges.values
                        .firstOrNull { exchange -> !exchange.completion.isCompleted }
                    if (activeExchange != null) {
                        return@tokenLock null
                    }

                    val exchangeId = ++nextTokenExchangeId
                    val completion = CompletableDeferred<Unit>()
                    val pendingGeneration = nextLifecycleGenerationLocked()
                    activeTokenExchanges[exchangeId] = ActiveTokenExchange(
                        generation = pendingGeneration,
                        completion = completion
                    )
                    TokenExchange(
                        id = exchangeId,
                        generation = pendingGeneration
                    )
                }
            }
        }
        if (exchange != null) {
            return exchange
        }
        val running = activeExchange ?: return null
        try {
            running.completion.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!isCommittedExchangeStillPublishable(running)) {
                throw e
            }
        }
        return null
    }

    private suspend fun isCommittedExchangeStillPublishable(exchange: ActiveTokenExchange): Boolean {
        val committedGeneration = exchange.committedGeneration ?: return false
        return isGenerationCurrentAndPublishable(committedGeneration)
    }

    private fun removeActiveTokenExchangesMatching(predicate: (ActiveTokenExchange) -> Boolean) {
        val removed = activeTokenExchanges.entries
            .filter { (_, exchange) -> predicate(exchange) }
        removed.forEach { (id, exchange) ->
            activeTokenExchanges.remove(id)
            if (!exchange.completion.isCompleted) {
                exchange.completion.completeExceptionally(LoginSupersededException())
            }
        }
    }

    private suspend fun endTokenExchange(exchangeId: Long, failure: Throwable?) {
        tokenExchangeMutex.withLock {
            val completion = activeTokenExchanges.remove(exchangeId)?.completion ?: return@withLock
            if (failure == null) {
                completion.complete(Unit)
            } else {
                completion.completeExceptionally(failure)
            }
        }
    }

    private fun completeActiveTokenExchangesAtOrBeforeLocked(generation: Long) {
        removeActiveTokenExchangesMatching { exchange ->
            exchange.generation <= generation
        }
    }

    private suspend fun storeTokenResponseIfGenerationCurrent(
        response: AccessTokenResponse,
        write: TokenWrite,
        expectedGeneration: Long
    ): Long? =
        tokenExchangeMutex.withLock {
            sessionMutex.withLock {
                persistedSessionWriteMutex.withLock {
                    refreshSessionStateFromStorageLocked()
                    val replaceSession = write is TokenWrite.NewSession
                    val canStore = if (replaceSession) {
                        activeTokenExchanges.values.any { exchange ->
                            exchange.generation == expectedGeneration &&
                                !exchange.completion.isCompleted
                        }
                    } else {
                        sessionGeneration == expectedGeneration &&
                            committedTokenGeneration == expectedGeneration &&
                            isCurrentSessionCommittedAndPublishableLocked()
                    }
                    if (!canStore) {
                        null
                    } else {
                        val storedGeneration = withContext(NonCancellable) {
                            storeTokenResponseLocked(
                                response = response,
                                write = write,
                                commitGeneration = expectedGeneration
                            )
                        }
                        if (replaceSession) {
                            activeTokenExchanges.values
                                .firstOrNull { exchange -> exchange.generation == expectedGeneration }
                                ?.committedGeneration = storedGeneration
                        }
                        storedGeneration
                    }
                }
            }
        }

    private suspend fun invalidateLocalSessionLocked(): SessionInvalidationResult {
        return persistedSessionWriteMutex.withLock {
            refreshSessionStateFromStorageLocked()
            invalidateLocalSessionWithoutPersistedGateLocked()
        }
    }

    private suspend fun invalidateLocalSessionIfPersistedGenerationCurrentLocked(
        expectedGeneration: Long
    ): SessionInvalidationResult? {
        return persistedSessionWriteMutex.withLock {
            refreshSessionStateFromStorageLocked()
            if (sessionGeneration != expectedGeneration) {
                null
            } else {
                invalidateLocalSessionWithoutPersistedGateLocked()
            }
        }
    }

    private suspend fun invalidateLocalSessionWithoutPersistedGateLocked(): SessionInvalidationResult {
        val nextGeneration = nextLifecycleGenerationLocked()
        sessionGeneration = nextGeneration
        var failure: Exception? = null

        suspend fun attempt(block: suspend () -> Unit) {
            try {
                block()
            } catch (e: Exception) {
                if (failure == null) {
                    failure = e
                }
            }
        }

        attempt { authStorage.clearTokenCommitMetadata() }
        attempt { authStorage.storeSessionGeneration(nextGeneration) }
        attempt { authStorage.clearAllTokens() }

        return SessionInvalidationResult(
            generation = nextGeneration,
            failure = failure
        )
    }

    private suspend fun storeTokenResponseLocked(
        response: AccessTokenResponse,
        write: TokenWrite,
        commitGeneration: Long
    ): Long {
        val tokenResponse = TokenResponse.fromOidc(response)
        when (write) {
            is TokenWrite.NewSession -> authStorage.storeNewSessionTokens(tokenResponse, write.user)
            is TokenWrite.Refresh -> authStorage.storeTokens(tokenResponse, write.user)
        }
        val replaceSession = write is TokenWrite.NewSession
        tokenWriteGeneration = authStorage.retrieveTokenWriteGeneration()
        if (replaceSession && sessionGeneration != commitGeneration) {
            authStorage.storeSessionGeneration(commitGeneration)
            sessionGeneration = commitGeneration
        }
        authStorage.storeCommittedTokenGeneration(commitGeneration)
        committedTokenGeneration = commitGeneration
        committedTokenWriteGeneration = tokenWriteGeneration
        return commitGeneration
    }

    override suspend fun logout() {
        val tokenMaterial = captureLogoutTokenMaterialAndClearLocalSession()
        val failures = attemptRemoteLogout(
            tokenMaterial,
            RemoteLogoutMode.TOKEN_REVOCATION_ONLY
        )
        failures.forEach { failure ->
            val typeName = failure.exception::class.simpleName ?: "Exception"
            val platformError = failure.exception.platformAuthenticationErrorOrNull()
            val detail = if (platformError != null) {
                "$typeName, ${platformError.formatSummary()}"
            } else {
                typeName
            }
            logger.w { "Remote logout cleanup failed: ${failure.operation} ($detail)" }
        }
    }

    override suspend fun captureLogoutTokenMaterial(): LogoutTokenMaterial =
        sessionMutex.withLock {
            persistedSessionWriteMutex.withLock {
                refreshSessionStateFromStorageLocked()
                if (!isCurrentSessionCommittedAndPublishableLocked()) {
                    return@withLock LogoutTokenMaterial(refreshToken = null, idToken = null)
                }
                LogoutTokenMaterial(
                    refreshToken = authStorage.retrieveStoredRefreshToken(),
                    idToken = authStorage.retrieveStoredIdToken()
                )
            }
        }

    override suspend fun captureLogoutTokenMaterialAndClearLocalSession(): LogoutTokenMaterial {
        var tokenMaterial: LogoutTokenMaterial? = null
        var captureFailure: Exception? = null
        var invalidationResult: SessionInvalidationResult? = null
        tokenExchangeMutex.withLock {
            sessionMutex.withLock {
                persistedSessionWriteMutex.withLock {
                    refreshSessionStateFromStorageLocked()
                    try {
                        tokenMaterial = if (isCurrentSessionCommittedAndPublishableLocked()) {
                            LogoutTokenMaterial(
                                refreshToken = authStorage.retrieveStoredRefreshToken(),
                                idToken = authStorage.retrieveStoredIdToken()
                            )
                        } else {
                            LogoutTokenMaterial(refreshToken = null, idToken = null)
                        }
                    } catch (e: Exception) {
                        captureFailure = e
                    } finally {
                        invalidationResult = invalidateLocalSessionWithoutPersistedGateLocked()
                    }
                }
            }
            invalidationResult?.let { result ->
                completeActiveTokenExchangesAtOrBeforeLocked(result.generation)
            }
        }
        invalidationResult?.let { result ->
            result.failure?.let { throw it }
        }
        captureFailure?.let { throw LogoutTokenCaptureException(it) }
        return requireNotNull(tokenMaterial)
    }

    override suspend fun clearLocalSession() {
        val invalidationResult = tokenExchangeMutex.withLock {
            val result = sessionMutex.withLock {
                invalidateLocalSessionLocked()
            }
            completeActiveTokenExchangesAtOrBeforeLocked(result.generation)
            result
        }
        invalidationResult.failure?.let { throw it }
    }

    override suspend fun attemptRemoteLogout(
        tokenMaterial: LogoutTokenMaterial,
        mode: RemoteLogoutMode
    ): List<RemoteLogoutFailure> {
        val failures = mutableListOf<RemoteLogoutFailure>()

        tokenMaterial.refreshToken?.let { refreshToken ->
            try {
                oidcClient.revokeToken(refreshToken, configureTokenExchange)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                exception.cancellationCauseOrNull()?.let { throw it }
                failures += RemoteLogoutFailure(RemoteLogoutOperation.REVOKE_REFRESH_TOKEN, exception)
            }
        }

        if (
            RemoteLogoutOperation.END_SESSION in mode.operations &&
            AuthFlowFactoryProvider.isInitialized()
        ) {
            try {
                val endSessionFlow = AuthFlowFactoryProvider.factory.createEndSessionFlow(oidcClient)
                endSessionFlow.endSession(tokenMaterial.idToken) {
                    // optional post-logout actions
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                exception.cancellationCauseOrNull()?.let { throw it }
                failures += RemoteLogoutFailure(RemoteLogoutOperation.END_SESSION, exception)
            }
        }

        return failures
    }

    override suspend fun getAccessToken(): String? =
        sessionMutex.withLock {
            retrieveCurrentAccessTokenLocked()
        }

    override suspend fun isLoggedIn(): Boolean = getAccessToken() != null

    override suspend fun getCurrentUser(): UserInfo? =
        sessionMutex.withLock {
            persistedSessionWriteMutex.withLock {
                refreshSessionStateFromStorageLocked()
                if (!isCurrentSessionCommittedAndPublishableLocked()) {
                    return@withLock null
                }
                authStorage.retrieveUserInfo()?.withProfile(authStorage.retrieveFetchedProfile())
            }
        }

    override suspend fun captureProfileFetchSession(): ProfileFetchSession? =
        sessionMutex.withLock {
            persistedSessionWriteMutex.withLock {
                refreshSessionStateFromStorageLocked()
                if (!isCurrentSessionCommittedAndPublishableLocked()) {
                    return@withLock null
                }
                val accountId = authStorage.retrieveUserInfo()?.id?.takeIf { it.isNotBlank() } ?: return@withLock null
                ProfileFetchSession(
                    generation = sessionGeneration,
                    accountId = accountId,
                    fetchedAt = authStorage.retrieveFetchedProfile()?.takeIf { it.id == accountId }?.fetchedAt,
                    attemptedAt = authStorage.retrieveProfileFetchAttemptedAt()
                )
            }
        }

    override suspend fun recordProfileFetchAttempt(session: ProfileFetchSession, attemptedAt: Long): Boolean =
        sessionMutex.withLock {
            persistedSessionWriteMutex.withLock {
                if (!isProfileFetchSessionCurrentLocked(session)) {
                    return@withLock false
                }
                authStorage.storeProfileFetchAttemptedAt(attemptedAt)
                true
            }
        }

    /**
     * Stores the profile under the same guard as a token refresh: the session generation it was fetched for must still
     * be the committed one, so a logout or a sign-in (maybe to another account) during the request writes nothing. A
     * profile for another account is dropped without ending the session: the profile endpoint is no identity proof.
     */
    override suspend fun storeFetchedProfile(
        session: ProfileFetchSession,
        profile: FetchedProfile
    ): FetchedProfileWrite =
        sessionMutex.withLock {
            persistedSessionWriteMutex.withLock {
                if (!isProfileFetchSessionCurrentLocked(session)) {
                    logger.i { "Dropping a fetched profile: the session changed during the fetch" }
                    return@withLock FetchedProfileWrite.SESSION_CHANGED
                }
                if (profile.id != session.accountId) {
                    logger.w { "Dropping a fetched profile: it is for another account than the session's" }
                    return@withLock FetchedProfileWrite.OTHER_ACCOUNT
                }
                authStorage.storeFetchedProfile(profile)
                FetchedProfileWrite.STORED
            }
        }

    private suspend fun isProfileFetchSessionCurrentLocked(session: ProfileFetchSession): Boolean {
        refreshSessionStateFromStorageLocked()
        return sessionGeneration == session.generation &&
            committedTokenGeneration == session.generation &&
            isCurrentSessionCommittedAndPublishableLocked() &&
            authStorage.retrieveUserInfo()?.id == session.accountId
    }

    private suspend fun isGenerationCurrentAndPublishable(expectedGeneration: Long): Boolean =
        sessionMutex.withLock {
            persistedSessionWriteMutex.withLock {
                refreshSessionStateFromStorageLocked()
                sessionGeneration == expectedGeneration && isCurrentSessionCommittedAndPublishableLocked()
            }
        }

    private suspend fun refreshSessionStateFromStorageLocked() {
        sessionGeneration = authStorage.retrieveSessionGeneration()
        committedTokenGeneration = authStorage.retrieveCommittedTokenGeneration()
        tokenWriteGeneration = authStorage.retrieveTokenWriteGeneration()
        committedTokenWriteGeneration = authStorage.retrieveCommittedTokenWriteGeneration()
    }

    private suspend fun retrieveCurrentAccessTokenLocked(): String? {
        return persistedSessionWriteMutex.withLock {
            refreshSessionStateFromStorageLocked()
            if (!isCurrentSessionCommittedAndPublishableLocked()) {
                null
            } else {
                authStorage.retrieveStoredAccessToken()
            }
        }
    }

    private fun nextLifecycleGenerationLocked(): Long =
        sessionGeneration + 1

    private fun isCurrentSessionCommittedAndPublishableLocked(): Boolean =
        committedTokenGeneration == sessionGeneration &&
            committedTokenWriteGeneration == tokenWriteGeneration

    companion object {
        private val tokenExchangeMutex = Mutex()
        private val activeTokenExchanges = mutableMapOf<Long, ActiveTokenExchange>()
        private var nextTokenExchangeId = 0L
        private val persistedSessionWriteMutex = Mutex()
    }
}

private fun Throwable.cancellationCauseOrNull(): CancellationException? {
    var current: Throwable? = this
    while (current != null) {
        if (current is CancellationException) {
            return current
        }
        current = current.cause
    }
    return null
}

/**
 * Refresh failures that keep the session. Ktor's request, connect and socket timeouts are all [IOException]s.
 * OIDC can also wrap a coroutine timeout while the caller is still active. Caller cancellation is handled first.
 */
internal fun Exception.isTransientRefreshFailure(): Boolean = when (this) {
    is OpenIdConnectException.TechnicalFailure -> generateSequence(cause) { it.cause }.any {
        it is IOException || it is TimeoutCancellationException
    }
    is OpenIdConnectException.UnsuccessfulTokenRequest ->
        statusCode.value >= 500 || statusCode.value == 408 || statusCode.value == 429
    is IOException -> true
    else -> false
}
