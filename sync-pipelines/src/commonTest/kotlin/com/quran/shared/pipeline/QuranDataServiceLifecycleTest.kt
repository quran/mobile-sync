@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package com.quran.shared.pipeline

import com.quran.shared.auth.model.AuthState
import com.quran.shared.auth.model.AuthConfig
import com.quran.shared.auth.model.AuthRuntimeConfig
import com.quran.shared.auth.model.UserInfo
import com.quran.shared.auth.repository.AuthRepository
import com.quran.shared.auth.repository.LogoutTokenMaterial
import com.quran.shared.auth.repository.RemoteLogoutFailure
import com.quran.shared.auth.repository.RemoteLogoutMode
import com.quran.shared.auth.repository.RemoteLogoutOperation
import com.quran.shared.auth.service.AuthSessionPublicationGuard
import com.quran.shared.auth.service.AuthService
import com.quran.shared.auth.di.AuthModule
import com.quran.shared.di.AppScope
import com.quran.shared.persistence.input.PersistenceImportData
import com.quran.shared.persistence.input.PersistenceImportResult
import com.quran.shared.persistence.di.PersistenceModule
import com.quran.shared.persistence.model.AyahBookmark
import com.quran.shared.persistence.model.AyahHighlight
import com.quran.shared.persistence.model.AyahHighlightColor
import com.quran.shared.persistence.model.AyahReadingBookmark
import com.quran.shared.persistence.model.Collection
import com.quran.shared.persistence.model.CollectionAyahBookmark
import com.quran.shared.persistence.model.EmptyReadingBookmark
import com.quran.shared.persistence.model.Mushaf
import com.quran.shared.persistence.model.Note
import com.quran.shared.persistence.model.NoteRange
import com.quran.shared.persistence.model.PageReadingBookmark
import com.quran.shared.persistence.model.ReadingBookmark
import com.quran.shared.persistence.model.ReadingBookmarkSlot
import com.quran.shared.persistence.model.ReadingSession
import com.quran.shared.persistence.repository.PersistenceResetRepository
import com.quran.shared.persistence.model.BookmarkCollectionsReplacementResult
import com.quran.shared.persistence.repository.bookmark.repository.BookmarksRepository
import com.quran.shared.persistence.repository.collection.repository.CollectionsRepository
import com.quran.shared.persistence.repository.collectionbookmark.repository.CollectionBookmarksRepository
import com.quran.shared.persistence.repository.importdata.PersistenceImportRepository
import com.quran.shared.persistence.repository.note.repository.NotesRepository
import com.quran.shared.persistence.repository.readingbookmark.repository.ReadingBookmarksRepository
import com.quran.shared.persistence.repository.readingsession.repository.ReadingSessionsRepository
import com.quran.shared.persistence.util.PlatformDateTime
import com.quran.shared.persistence.util.toPlatform
import com.quran.shared.pipeline.sync.SynchronizationClient
import com.quran.shared.syncv2.db.SyncV2Database
import com.quran.shared.persistence.repository.PersistenceResetRepositoryImpl
import com.quran.shared.syncv2.SyncStore
import com.russhwolf.settings.MapSettings
import com.russhwolf.settings.coroutines.toSuspendSettings
import com.quran.shared.pipeline.storage.MobileSyncStorageModule
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.DependencyGraph
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.createDynamicGraphFactory
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class QuranDataServiceLifecycleTest {
    private val dispatcher = StandardTestDispatcher()
    private val fixtures = mutableListOf<QuranDataServiceFixture>()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        runTest(dispatcher) {
            fixtures.forEach { it.clearAndJoin() }
            fixtures.clear()
            advanceUntilIdle()
        }
        Dispatchers.resetMain()
    }

    private fun quranDataServiceFixture(
        authRepository: ServiceAuthRepository = ServiceAuthRepository(),
        resetRepository: ServiceResetRepository = ServiceResetRepository(),
        lifecycleStore: SettingsSessionLifecycleStateStore =
            SettingsSessionLifecycleStateStore(MapSettings().toSuspendSettings()),
        useRecordingSyncClient: Boolean = false
    ): QuranDataServiceFixture =
        QuranDataServiceFixture(
            authRepository = authRepository,
            resetRepository = resetRepository,
            lifecycleStore = lifecycleStore,
            useRecordingSyncClient = useRecordingSyncClient
        ).also { fixtures += it }

    /** A lifecycle store on the test scheduler, so [advanceUntilIdle] also waits for its reads. */
    private fun virtualTimeLifecycleStore() = SettingsSessionLifecycleStateStore(MapSettings().toSuspendSettings(dispatcher))

    private suspend fun TestScope.advanceUntilResetCleared(
        lifecycleStore: SettingsSessionLifecycleStateStore
    ): SessionLifecycleState {
        repeat(100) {
            advanceUntilIdle()
            val state = lifecycleStore.snapshot()
            if (!state.resetInProgress) {
                return state
            }
            yield()
        }
        throw AssertionError(
            "Timed out waiting for startup reset recovery to finish; " +
                "last state=${lifecycleStore.snapshot()}"
        )
    }

    @Test
    fun `clearLocalData false throws exact unsupported message`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture()
        advanceUntilIdle()

        val error = assertFailsWith<UnsupportedOperationException> {
            fixture.service.logout(clearLocalData = false)
        }

        assertEquals("Keep-local logout is not implemented yet", error.message)
        fixture.clearAndJoin()
    }

    @Test
    fun `clearAndJoin cancels auth startup work before returning`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(
                accessToken = "access-token",
                blockFirstRefresh = true
            )
        )
        advanceUntilIdle()
        withContext(Dispatchers.Default) {
            withTimeout(1_000) {
                fixture.authRepository.firstRefreshStarted.await()
            }
        }

        try {
            fixture.clearAndJoin()

            assertEquals(true, fixture.authRepository.firstRefreshCancelled.isCompleted)
        } finally {
            fixture.authRepository.firstRefreshCanFinish.complete(Unit)
            advanceUntilIdle()
        }
    }

    @Test
    fun `a stored session at launch brings the app start sync forward instead of signing in`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(accessToken = "access-token"),
            lifecycleStore = virtualTimeLifecycleStore(),
            useRecordingSyncClient = true
        )
        advanceUntilIdle()

        assertIs<AuthState.Success>(fixture.service.authState.value)
        assertEquals(1, fixture.syncClient.applicationStartedCount)
        assertEquals(1 to 0, fixture.syncClient.sessionRestoredCount to fixture.syncClient.signedInCount, "restored, signed in")
    }

    @Test
    fun `a sign-in syncs as one and a token refresh starts no sync`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(lifecycleStore = virtualTimeLifecycleStore(), useRecordingSyncClient = true)
        advanceUntilIdle()
        val authFacade = SyncAuthService(fixture.authService, fixture.service, fixture.lifecycleCoordinator)

        authFacade.login()
        advanceUntilIdle()
        assertEquals(0 to 1, fixture.syncClient.sessionRestoredCount to fixture.syncClient.signedInCount, "restored, signed in")
        // A refresh that publishes the session again with a new profile, so authState emits another Success.
        fixture.authRepository.currentUser = UserInfo(id = "user-1", name = "Renamed")
        assertTrue(fixture.authService.forceRefreshAccessToken())
        advanceUntilIdle()

        assertEquals(UserInfo(id = "user-1", name = "Renamed"), assertIs<AuthState.Success>(fixture.service.authState.value).userInfo)
        assertEquals(0 to 1, fixture.syncClient.sessionRestoredCount to fixture.syncClient.signedInCount, "no sync for the refresh")
    }

    @Test
    fun `a sign-in hands its UI locales to the auth repository`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(lifecycleStore = virtualTimeLifecycleStore())
        advanceUntilIdle()
        val authFacade = SyncAuthService(fixture.authService, fixture.service, fixture.lifecycleCoordinator)

        authFacade.login(uiLocales = listOf("ar"))

        assertEquals(listOf(listOf("ar")), fixture.authRepository.loginUiLocales)
    }

    @Test
    fun `remote logout failures return warnings after local auth data and token are cleared`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(
                refreshToken = "refresh-token",
                idToken = "id-token",
                remoteFailures = listOf(
                    RemoteLogoutFailure(RemoteLogoutOperation.REVOKE_REFRESH_TOKEN, Exception("revoke failed"))
                )
            )
        )
        fixture.seedSyncState()
        advanceUntilIdle()

        val result = fixture.service.logout()

        assertEquals(
            listOf(
                LogoutWarning(LogoutWarningType.REVOKE_TOKEN_FAILED, "revoke failed")
            ),
            result.warnings
        )
        assertEquals(null, fixture.authRepository.getAccessToken())
        assertEquals(1, fixture.resetRepository.deleteCount)
        fixture.assertSyncStateWiped()
        assertEquals(
            listOf(RemoteLogoutMode.TOKEN_REVOCATION_ONLY),
            fixture.authRepository.remoteLogoutModes
        )
        fixture.clearAndJoin()
    }

    @Test
    fun `managed logout clears published auth before waiting for sync drain`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(
                accessToken = "access-token",
                refreshToken = "refresh-token",
                idToken = "id-token",
                blockFirstAuthHeaders = true
            )
        )

        advanceUntilIdle()
        withContext(kotlinx.coroutines.Dispatchers.Default) {
            withTimeout(1_000) {
                fixture.authRepository.firstAuthHeadersStarted.await()
            }
        }

        val logoutJob = launch {
            fixture.service.logout()
        }
        try {
            advanceUntilIdle()

            fixture.awaitResetInProgress()
            assertEquals(true, fixture.lifecycleStore.snapshot().resetInProgress)
            withContext(Dispatchers.Default) {
                withTimeout(1_000) {
                    while (fixture.service.authState.value != AuthState.Idle) {
                        yield()
                    }
                }
            }
            assertEquals(AuthState.Idle, fixture.service.authState.value)
            assertEquals(false, fixture.authService.isLoggedIn())
            assertEquals(null, fixture.authService.getAccessToken())
            assertEquals(emptyMap(), fixture.authService.getAuthHeaders())
            assertEquals(false, logoutJob.isCompleted)
        } finally {
            fixture.authRepository.firstAuthHeadersCanFinish.complete(Unit)
        }

        logoutJob.join()
        advanceUntilIdle()

        assertEquals(1, fixture.resetRepository.deleteCount)
        fixture.assertSyncStateWiped()
        fixture.clearAndJoin()
    }

    @Test
    fun `managed logout clears published auth before waiting for active mutating write drain`() = runTest(dispatcher) {
        val activeWriteCanFinish = CompletableDeferred<Unit>()
        val activeWriteStarted = CompletableDeferred<Unit>()
        val fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(
                accessToken = "access-token",
                refreshToken = "refresh-token",
                idToken = "id-token"
            )
        )
        advanceUntilIdle()
        fixture.authService.refreshAccessTokenIfNeeded()
        assertEquals(true, fixture.authService.isLoggedIn())

        val activeWrite = launch {
            fixture.lifecycleCoordinator.withMutatingWrite {
                activeWriteStarted.complete(Unit)
                activeWriteCanFinish.await()
            }
        }
        activeWriteStarted.await()

        val logoutJob = launch {
            fixture.service.logout()
        }
        advanceUntilIdle()

        fixture.awaitResetInProgress()
        assertEquals(true, fixture.lifecycleStore.snapshot().resetInProgress)
        withContext(Dispatchers.Default) {
            withTimeout(1_000) {
                while (fixture.service.authState.value != AuthState.Idle) {
                    yield()
                }
            }
        }
        assertEquals(AuthState.Idle, fixture.service.authState.value)
        assertEquals(false, fixture.authService.isLoggedIn())
        assertEquals(null, fixture.authService.getAccessToken())
        assertEquals(emptyMap(), fixture.authService.getAuthHeaders())
        assertEquals(0, fixture.resetRepository.deleteCount)
        assertEquals(false, logoutJob.isCompleted)

        activeWriteCanFinish.complete(Unit)
        activeWrite.join()
        logoutJob.join()
        advanceUntilIdle()

        assertEquals(1, fixture.resetRepository.deleteCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `remote logout cleanup runs only after local data auth and sync token are cleared`() = runTest(dispatcher) {
        lateinit var fixture: QuranDataServiceFixture
        fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(
                accessToken = "access-token",
                refreshToken = "refresh-token",
                idToken = "id-token",
                onAttemptRemoteLogout = {
                    assertEquals(null, fixture.authRepository.getAccessToken())
                    assertEquals(1, fixture.resetRepository.deleteCount)
                    fixture.assertSyncStateWiped()
                }
            )
        )
        fixture.seedSyncState()
        advanceUntilIdle()

        fixture.service.logout()

        assertEquals(1, fixture.authRepository.remoteLogoutAttemptCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `sync auth facade logout uses managed reset coordinator`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(
                accessToken = "access-token",
                refreshToken = "refresh-token",
                idToken = "id-token"
            )
        )
        val authFacade = SyncAuthService(fixture.authService, fixture.service, fixture.lifecycleCoordinator)
        fixture.seedSyncState()
        advanceUntilIdle()

        val result = authFacade.logout()

        assertEquals(emptyList(), result.warnings)
        assertEquals(null, fixture.authRepository.getAccessToken())
        assertEquals(1, fixture.resetRepository.deleteCount)
        fixture.assertSyncStateWiped()
        fixture.clearAndJoin()
    }

    @Test
    fun `sync auth facade reports whether authentication is configured`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture()

        val unconfiguredAuthFacade = SyncAuthService(
            fixture.authService,
            fixture.service,
            fixture.lifecycleCoordinator
        )
        val configuredAuthFacade = SyncAuthService(
            fixture.authService,
            fixture.service,
            fixture.lifecycleCoordinator,
            AuthRuntimeConfig.Configured(AuthConfig(clientId = "client-id"))
        )

        assertFalse(unconfiguredAuthFacade.isAuthenticationConfigured)
        assertTrue(configuredAuthFacade.isAuthenticationConfigured)
        fixture.clearAndJoin()
    }

    @Test
    fun `sync auth facade login throws during reset before committing tokens`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture()
        val authFacade = SyncAuthService(fixture.authService, fixture.service, fixture.lifecycleCoordinator)
        advanceUntilIdle()

        fixture.lifecycleCoordinator.runManagedReset {
            assertFailsWith<SessionResetInProgressException> {
                authFacade.login()
            }
        }

        assertEquals(null, fixture.authRepository.getAccessToken())
        assertEquals(0, fixture.authRepository.loginCalls)
        fixture.clearAndJoin()
    }

    @Test
    fun `remote logout cancellation propagates instead of returning warning`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(
                accessToken = "access-token",
                refreshToken = "refresh-token",
                idToken = "id-token",
                remoteLogoutException = CancellationException("remote logout cancelled")
            )
        )
        fixture.seedSyncState()
        advanceUntilIdle()

        assertFailsWith<CancellationException> {
            fixture.service.logout()
        }

        assertEquals(null, fixture.authRepository.getAccessToken())
        assertEquals(1, fixture.resetRepository.deleteCount)
        fixture.assertSyncStateWiped()
        fixture.clearAndJoin()
    }

    @Test
    fun `logout token capture failure still clears local auth data and token`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(
                accessToken = "access-token",
                refreshToken = "refresh-token",
                idToken = "id-token",
                throwOnLogoutTokenCapture = true
            )
        )
        fixture.seedSyncState()
        advanceUntilIdle()

        val result = fixture.service.logout()

        assertEquals(
            listOf(
                LogoutWarning(LogoutWarningType.REVOKE_TOKEN_FAILED, "token capture failed")
            ),
            result.warnings
        )
        assertEquals(null, fixture.authRepository.getAccessToken())
        assertEquals(1, fixture.resetRepository.deleteCount)
        fixture.assertSyncStateWiped()
        fixture.clearAndJoin()
    }

    @Test
    fun `startup recovery completes persisted reset before normal use`() = runTest(dispatcher) {
        val settings = MapSettings().toSuspendSettings()
        val lifecycleStore = SettingsSessionLifecycleStateStore(settings)
        lifecycleStore.beginReset()
        val fixture = quranDataServiceFixture(
            lifecycleStore = lifecycleStore,
            useRecordingSyncClient = true
        )

        assertEquals(
            SessionLifecycleState(epoch = 1L, resetInProgress = false),
            advanceUntilResetCleared(lifecycleStore)
        )

        assertEquals(SessionLifecycleState(epoch = 1L, resetInProgress = false), lifecycleStore.snapshot())
        assertEquals(1, fixture.resetRepository.deleteCount)
        fixture.assertSyncStateWiped()
        fixture.clearAndJoin()
    }

    @Test
    fun `startup persisted reset suppresses stale stored auth publication`() = runTest(dispatcher) {
        val settings = MapSettings().toSuspendSettings()
        val lifecycleStore = SettingsSessionLifecycleStateStore(settings)
        lifecycleStore.beginReset()
        val fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(
                accessToken = "stale-access-token",
                refreshToken = "stale-refresh-token",
                idToken = "stale-id-token"
            ),
            lifecycleStore = lifecycleStore,
            useRecordingSyncClient = true
        )

        assertEquals(
            SessionLifecycleState(epoch = 1L, resetInProgress = false),
            advanceUntilResetCleared(lifecycleStore)
        )

        assertEquals(AuthState.Idle, fixture.service.authState.value)
        assertEquals(false, fixture.authService.isLoggedIn())
        assertEquals(null, fixture.authService.getAccessToken())
        assertEquals(null, fixture.authRepository.getAccessToken())
        assertEquals(1, fixture.resetRepository.deleteCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `sync auth facade waits for startup reset recovery`() = runTest(dispatcher) {
        val settings = MapSettings().toSuspendSettings()
        val lifecycleStore = SettingsSessionLifecycleStateStore(settings)
        lifecycleStore.beginReset()
        val fixture = quranDataServiceFixture(
            resetRepository = ServiceResetRepository(failDelete = true),
            lifecycleStore = lifecycleStore,
            useRecordingSyncClient = true
        )
        val authFacade = SyncAuthService(fixture.authService, fixture.service, fixture.lifecycleCoordinator)
        advanceUntilIdle()

        val error = assertFailsWith<IllegalStateException> {
            authFacade.login()
        }

        assertEquals("delete failed", error.message)
        assertEquals(0, fixture.authRepository.loginCalls)
        fixture.clearAndJoin()
    }

    @Test
    fun `startup reset recovery failure can be retried`() = runTest(dispatcher) {
        val settings = MapSettings().toSuspendSettings()
        val lifecycleStore = SettingsSessionLifecycleStateStore(settings)
        lifecycleStore.beginReset()
        val resetRepository = ServiceResetRepository(transientDeleteFailures = 1)
        val fixture = quranDataServiceFixture(
            resetRepository = resetRepository,
            lifecycleStore = lifecycleStore,
            useRecordingSyncClient = true
        )
        val authFacade = SyncAuthService(fixture.authService, fixture.service, fixture.lifecycleCoordinator)

        val error = assertFailsWith<IllegalStateException> {
            fixture.service.awaitInitialization()
        }
        assertEquals("delete failed", error.message)
        assertEquals(1, resetRepository.deleteAttempts)
        assertTrue(lifecycleStore.snapshot().resetInProgress)

        fixture.service.awaitInitialization()
        authFacade.login()
        advanceUntilIdle()

        assertEquals(1, fixture.authRepository.loginCalls)
        assertEquals(2, resetRepository.deleteAttempts)
        assertEquals(1, resetRepository.deleteCount)
        assertFalse(lifecycleStore.snapshot().resetInProgress)
        fixture.clearAndJoin()
    }

    @Test
    fun `mutating calls throw during reset and logged out writes are allowed after reset`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture()
        advanceUntilIdle()

        fixture.lifecycleCoordinator.runManagedReset {
            assertFailsWith<SessionResetInProgressException> {
                fixture.service.addCollection("Blocked")
            }
        }

        fixture.service.addCollection("Allowed")

        assertEquals(1, fixture.collectionsRepository.addCalls.size)
        fixture.clearAndJoin()
    }

    @Test
    fun `a return to the foreground is skipped during a reset and forwarded otherwise`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        advanceUntilIdle()

        fixture.lifecycleCoordinator.runManagedReset {
            fixture.service.syncOnForeground()
        }
        assertEquals(0, fixture.syncClient.appForegroundedCount, "skipped during the reset")

        fixture.service.syncOnForeground()

        assertEquals(1, fixture.syncClient.appForegroundedCount)
        assertEquals(0, fixture.syncClient.localDataUpdatedCount, "not a local change")
        fixture.clearAndJoin()
    }

    @Test
    fun `a sync now is unavailable during a reset and forwarded otherwise`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        advanceUntilIdle()

        assertEquals(SyncNowResult.Unavailable, fixture.lifecycleCoordinator.runManagedReset { fixture.service.syncNow() })
        assertEquals(0, fixture.syncClient.syncNowCount)

        assertEquals(SyncNowResult.SignedOut, fixture.service.syncNow())
        assertEquals(1, fixture.syncClient.syncNowCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `a sync now after a failed launch recovery throws its failure`() = runTest(dispatcher) {
        val lifecycleStore = SettingsSessionLifecycleStateStore(MapSettings().toSuspendSettings())
        lifecycleStore.beginReset()
        val fixture = quranDataServiceFixture(
            resetRepository = ServiceResetRepository(failDelete = true),
            lifecycleStore = lifecycleStore,
            useRecordingSyncClient = true
        )
        advanceUntilIdle()

        assertFailsWith<IllegalStateException> { fixture.service.syncNow() }
        assertEquals(0, fixture.syncClient.syncNowCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `cancelling a sync now during launch recovery cancels it`() = runTest(dispatcher) {
        val lifecycleStore = SettingsSessionLifecycleStateStore(MapSettings().toSuspendSettings())
        lifecycleStore.beginReset()
        val fixture = quranDataServiceFixture(lifecycleStore = lifecycleStore, useRecordingSyncClient = true)
        val recovery = CompletableDeferred<Unit>()
        fixture.syncClient.cancelSyncingAndJoinHold = recovery
        var outcome: Result<SyncNowResult>? = null
        val caller = launch { outcome = runCatching { fixture.service.syncNow() } }
        advanceUntilIdle()
        withContext(Dispatchers.Default) {
            withTimeout(1_000) { fixture.syncClient.cancelSyncingAndJoinReached.await() }
        }

        caller.cancel()
        caller.join()

        assertIs<CancellationException>(outcome?.exceptionOrNull())
        recovery.complete(Unit)
        fixture.clearAndJoin()
    }

    @Test
    fun `a sync now when the service is cleared before launch recovery returns unavailable`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        val syncNow = async { fixture.service.syncNow() }

        fixture.service.clear()

        assertEquals(SyncNowResult.Unavailable, syncNow.await())
        fixture.clearAndJoin()
    }

    @Test
    fun `updateCollection delegates to repository and triggers local sync`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        advanceUntilIdle()

        val result = fixture.service.updateCollection("collection-local-id", "Updated collection")

        val call = fixture.collectionsRepository.updateCalls.single()
        val timestamp = assertNotNull(call.timestamp)
        assertEquals(Collection("Updated collection", timestamp, "collection-local-id"), result)
        assertEquals(CollectionUpdateCall("collection-local-id", "Updated collection", timestamp), call)
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `updateCollection with timestamp delegates to repository and triggers local sync`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        val timestamp = Instant.fromEpochMilliseconds(42).toPlatform()
        advanceUntilIdle()

        val result = fixture.service.updateCollection("collection-local-id", "Updated collection", timestamp)

        assertEquals(Collection("Updated collection", timestamp, "collection-local-id"), result)
        assertEquals(
            listOf(CollectionUpdateCall("collection-local-id", "Updated collection", timestamp)),
            fixture.collectionsRepository.updateCalls
        )
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `collectionsWithBookmarks puts default first and excludes other system collections`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture()
        fixture.collectionsRepository.collections.value = listOf(
            Collection("Study", testTimestamp(), "7"),
            Collection("system:highlights:green", testTimestamp(), "8", isSystem = true),
            Collection("Favorites", testTimestamp(), "6", isDefault = true, isSystem = true)
        )
        advanceUntilIdle()

        val result = fixture.service.collectionsWithBookmarks.first()

        assertEquals(listOf("6", "7"), result.map { it.collection.id })
        assertTrue(result.first().collection.isDefault)
        assertFalse("8" in fixture.collectionBookmarksRepository.flowRequests)
        fixture.clearAndJoin()
    }

    @Test
    fun `highlights exposes repository flow`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture()
        val highlight = AyahHighlight(2, 255, AyahHighlightColor.PURPLE, testTimestamp())
        fixture.collectionBookmarksRepository.highlights.value = listOf(highlight)

        assertEquals(listOf(highlight), fixture.service.highlights.first())
        fixture.clearAndJoin()
    }

    @Test
    fun `deleteReadingSession returns false without triggering sync when nothing is deleted`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        fixture.readingSessionsRepository.deleteResult = false
        advanceUntilIdle()

        val result = fixture.service.deleteReadingSession(2, 255)

        assertFalse(result)
        assertEquals(listOf(ReadingSessionDeleteCall(2, 255)), fixture.readingSessionsRepository.deleteCalls)
        assertEquals(0, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `deleteReadingSession returns true and triggers sync when deletion succeeds`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        fixture.readingSessionsRepository.deleteResult = true
        advanceUntilIdle()

        val result = fixture.service.deleteReadingSession(2, 255)

        assertTrue(result)
        assertEquals(listOf(ReadingSessionDeleteCall(2, 255)), fixture.readingSessionsRepository.deleteCalls)
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `addCollection returns repository collection and triggers local sync`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        advanceUntilIdle()

        val result = fixture.service.addCollection("Favorites")

        val call = fixture.collectionsRepository.addCalls.single()
        val timestamp = assertNotNull(call.timestamp)
        assertEquals(Collection("Favorites", timestamp, "collection-1"), result)
        assertEquals(CollectionAddCall("Favorites", timestamp), call)
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `addCollection with timestamp returns repository collection and triggers local sync`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        val timestamp = Instant.fromEpochMilliseconds(42).toPlatform()
        advanceUntilIdle()

        val result = fixture.service.addCollection("Favorites", timestamp)

        assertEquals(Collection("Favorites", timestamp, "collection-1"), result)
        assertEquals(listOf(CollectionAddCall("Favorites", timestamp)), fixture.collectionsRepository.addCalls)
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `setHighlight returns repository highlight and triggers local sync`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        advanceUntilIdle()

        val result = fixture.service.setHighlight(2, 255, AyahHighlightColor.BLUE)

        val call = fixture.collectionBookmarksRepository.setHighlightCalls.single()
        assertEquals(2, call.sura)
        assertEquals(255, call.ayah)
        assertEquals(AyahHighlightColor.BLUE, call.color)
        assertEquals(
            AyahHighlight(2, 255, AyahHighlightColor.BLUE, call.timestamp),
            result
        )
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `setHighlight forwards explicit timestamp`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        val timestamp = Instant.fromEpochMilliseconds(42).toPlatform()
        advanceUntilIdle()

        val result = fixture.service.setHighlight(2, 255, AyahHighlightColor.BLUE, timestamp)

        assertEquals(
            HighlightSetCall(2, 255, AyahHighlightColor.BLUE, timestamp),
            fixture.collectionBookmarksRepository.setHighlightCalls.single()
        )
        assertEquals(AyahHighlight(2, 255, AyahHighlightColor.BLUE, timestamp), result)
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `deleteHighlight triggers local sync only when a highlight was deleted`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        advanceUntilIdle()

        fixture.collectionBookmarksRepository.deleteHighlightResult = false
        assertFalse(fixture.service.deleteHighlight(2, 255))
        assertEquals(0, fixture.syncClient.localDataUpdatedCount)

        fixture.collectionBookmarksRepository.deleteHighlightResult = true
        assertTrue(fixture.service.deleteHighlight(2, 255))
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        assertEquals(
            listOf(HighlightDeleteCall(2, 255), HighlightDeleteCall(2, 255)),
            fixture.collectionBookmarksRepository.deleteHighlightCalls.map {
                HighlightDeleteCall(it.sura, it.ayah)
            }
        )
        fixture.clearAndJoin()
    }

    @Test
    fun `deleteHighlights triggers local sync only when a highlight was deleted`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        advanceUntilIdle()

        fixture.collectionBookmarksRepository.deleteHighlightsResult = 0
        assertEquals(0, fixture.service.deleteHighlights(AyahHighlightColor.BLUE))
        assertEquals(0, fixture.syncClient.localDataUpdatedCount)

        fixture.collectionBookmarksRepository.deleteHighlightsResult = 3
        assertEquals(3, fixture.service.deleteHighlights(AyahHighlightColor.GREEN))
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        assertEquals(
            listOf(AyahHighlightColor.BLUE, AyahHighlightColor.GREEN),
            fixture.collectionBookmarksRepository.deleteHighlightsCalls
        )
        fixture.clearAndJoin()
    }

    @Test
    fun `removeAllAyahBookmarksFromCollection triggers local sync only when a membership was removed`() =
        runTest(dispatcher) {
            val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
            advanceUntilIdle()

            fixture.collectionBookmarksRepository.removeAllFromCollectionResult = 0
            assertEquals(0, fixture.service.removeAllAyahBookmarksFromCollection("empty-id"))
            assertEquals(0, fixture.syncClient.localDataUpdatedCount)

            fixture.collectionBookmarksRepository.removeAllFromCollectionResult = 2
            assertEquals(2, fixture.service.removeAllAyahBookmarksFromCollection("collection-id"))
            assertEquals(1, fixture.syncClient.localDataUpdatedCount)
            assertEquals(
                listOf("empty-id", "collection-id"),
                fixture.collectionBookmarksRepository.removeAllFromCollectionCalls
            )
            fixture.clearAndJoin()
        }

    @Test
    fun `removeAyahBookmarkFromCollection returns false without triggering sync when nothing is removed`() =
        runTest(dispatcher) {
            val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
            fixture.collectionBookmarksRepository.removeFromCollectionResult = false
            advanceUntilIdle()

            val result = fixture.service.removeAyahBookmarkFromCollection("collection-id", "bookmark-id")

            assertFalse(result)
            assertEquals(
                listOf(CollectionBookmarkRemoveCall("collection-id", "bookmark-id")),
                fixture.collectionBookmarksRepository.removeFromCollectionCalls
            )
            assertEquals(0, fixture.syncClient.localDataUpdatedCount)
            fixture.clearAndJoin()
        }

    @Test
    fun `removeAyahBookmarkFromCollection returns true and triggers sync when a membership is removed`() =
        runTest(dispatcher) {
            val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
            fixture.collectionBookmarksRepository.removeFromCollectionResult = true
            advanceUntilIdle()

            val result = fixture.service.removeAyahBookmarkFromCollection("collection-id", "bookmark-id")

            assertTrue(result)
            assertEquals(
                listOf(CollectionBookmarkRemoveCall("collection-id", "bookmark-id")),
                fixture.collectionBookmarksRepository.removeFromCollectionCalls
            )
            assertEquals(1, fixture.syncClient.localDataUpdatedCount)
            fixture.clearAndJoin()
        }

    @Test
    fun `deleteCollection returns false without triggering sync when nothing is deleted`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        fixture.collectionsRepository.deleteResult = false
        advanceUntilIdle()

        val result = fixture.service.deleteCollection("collection-local-id")

        assertFalse(result)
        assertEquals(listOf(CollectionDeleteCall("collection-local-id")), fixture.collectionsRepository.deleteCalls)
        assertEquals(0, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `deleteCollection returns true and triggers sync when deletion succeeds`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        fixture.collectionsRepository.deleteResult = true
        advanceUntilIdle()

        val result = fixture.service.deleteCollection("collection-local-id")

        assertTrue(result)
        assertEquals(listOf(CollectionDeleteCall("collection-local-id")), fixture.collectionsRepository.deleteCalls)
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `deleteNote returns false without triggering sync when nothing is deleted`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        fixture.notesRepository.deleteResult = false
        advanceUntilIdle()

        val result = fixture.service.deleteNote("note-local-id")

        assertFalse(result)
        assertEquals(listOf(NoteDeleteCall("note-local-id")), fixture.notesRepository.deleteCalls)
        assertEquals(0, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `deleteNote returns true and triggers sync when deletion succeeds`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        fixture.notesRepository.deleteResult = true
        advanceUntilIdle()

        val result = fixture.service.deleteNote("note-local-id")

        assertTrue(result)
        assertEquals(listOf(NoteDeleteCall("note-local-id")), fixture.notesRepository.deleteCalls)
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }


    @Test
    fun `reset failure leaves marker active and blocks mutating writes`() = runTest(dispatcher) {
        val resetRepository = ServiceResetRepository(failDelete = true)
        val fixture = quranDataServiceFixture(resetRepository = resetRepository)
        advanceUntilIdle()

        assertFailsWith<IllegalStateException> {
            fixture.service.logout()
        }

        assertEquals(true, fixture.lifecycleStore.snapshot().resetInProgress)
        assertFailsWith<SessionResetInProgressException> {
            fixture.service.addCollection("Blocked")
        }
        fixture.clearAndJoin()
    }

    @Test
    fun `local auth clear failure aborts logout and leaves reset marker active`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(
                accessToken = "access-token",
                refreshToken = "refresh-token",
                idToken = "id-token",
                throwOnClearLocalSession = true
            )
        )
        fixture.seedSyncState()
        advanceUntilIdle()

        val error = assertFailsWith<IllegalStateException> {
            fixture.service.logout()
        }

        assertEquals("local session clear failed", error.message)
        assertEquals(true, fixture.lifecycleStore.snapshot().resetInProgress)
        assertEquals(0, fixture.resetRepository.deleteCount)
        fixture.assertSyncStateKept()
        assertEquals(0, fixture.authRepository.remoteLogoutAttemptCount)
        assertEquals("access-token", fixture.authRepository.getAccessToken())
        assertFailsWith<SessionResetInProgressException> {
            fixture.service.addCollection("Blocked")
        }
        fixture.clearAndJoin()
    }

    @Test
    fun `logout blocks mutating writes while token capture is suspended`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(
            authRepository = ServiceAuthRepository(
                accessToken = "access-token",
                refreshToken = "refresh-token",
                idToken = "id-token",
                suspendLogoutTokenCapture = true
            )
        )
        advanceUntilIdle()

        val logoutJob = launch {
            fixture.service.logout()
        }

        fixture.authRepository.logoutTokenCaptureStarted.await()
        try {
            assertEquals(AuthState.Idle, fixture.service.authState.value)
            assertEquals(false, fixture.authService.isLoggedIn())
            assertEquals(null, fixture.authService.getAccessToken())
            assertEquals(emptyMap(), fixture.authService.getAuthHeaders())
            assertFailsWith<SessionResetInProgressException> {
                fixture.service.addCollection("Blocked")
            }
            assertEquals(0, fixture.collectionsRepository.addCalls.size)
        } finally {
            fixture.authRepository.logoutTokenCaptureCanFinish.complete(Unit)
        }

        logoutJob.join()
        advanceUntilIdle()

        assertEquals(0, fixture.collectionsRepository.addCalls.size)
        fixture.clearAndJoin()
    }

    @Test
    fun `replaceAyahBookmarkCollections triggers sync only when memberships change`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        advanceUntilIdle()

        fixture.bookmarksRepository.replaceAyahResultChanged = true
        val changed = fixture.service.replaceAyahBookmarkCollections(2, 255, listOf("collection-a"))

        val changedCall = fixture.bookmarksRepository.replaceAyahCalls.single()
        val generatedTimestamp = assertNotNull(changedCall.timestamp)
        assertEquals(AyahBookmark(2, 255, "bookmark-replaced", generatedTimestamp), changed.bookmark)
        assertTrue(changed.changed)
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)

        fixture.bookmarksRepository.replaceAyahResultChanged = false
        val unchanged = fixture.service.replaceAyahBookmarkCollections(2, 255, listOf("collection-a"))

        assertEquals("bookmark-replaced", unchanged.bookmark?.id)
        assertFalse(unchanged.changed)
        assertEquals(2, fixture.bookmarksRepository.replaceAyahCalls.size)
        assertEquals(1, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `replaceAyahBookmarkCollections with timestamp delegates explicit timestamp`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        val timestamp = Instant.fromEpochMilliseconds(42).toPlatform()
        fixture.bookmarksRepository.replaceAyahResultChanged = false
        advanceUntilIdle()

        val result = fixture.service.replaceAyahBookmarkCollections(
            sura = 2,
            ayah = 255,
            collectionIds = listOf("collection-a"),
            timestamp = timestamp
        )

        assertEquals(AyahBookmark(2, 255, "bookmark-replaced", timestamp), result.bookmark)
        assertFalse(result.changed)
        assertEquals(
            listOf(BookmarkAyahCollectionsReplaceCall(2, 255, listOf("collection-a"), timestamp)),
            fixture.bookmarksRepository.replaceAyahCalls
        )
        assertEquals(0, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `clearing the service closes its sync client`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        advanceUntilIdle()

        fixture.service.clear()

        assertEquals(1, fixture.syncClient.closeCount)
        fixture.clearAndJoin()
    }

    @Test
    fun `empty replacement returns no change and skips sync when bookmark is missing`() = runTest(dispatcher) {
        val fixture = quranDataServiceFixture(useRecordingSyncClient = true)
        fixture.bookmarksRepository.replaceAyahResultChanged = false
        advanceUntilIdle()

        val result = fixture.service.replaceAyahBookmarkCollections(2, 255, emptyList())

        assertNull(result.bookmark)
        assertFalse(result.changed)
        assertEquals(0, fixture.syncClient.localDataUpdatedCount)
        fixture.clearAndJoin()
    }
}

private class QuranDataServiceFixture(
    val authRepository: ServiceAuthRepository = ServiceAuthRepository(),
    val resetRepository: ServiceResetRepository = ServiceResetRepository(),
    val lifecycleStore: SettingsSessionLifecycleStateStore =
        SettingsSessionLifecycleStateStore(MapSettings().toSuspendSettings()),
    useRecordingSyncClient: Boolean = false
) {
    val lifecycleCoordinator = SessionLifecycleCoordinator(lifecycleStore)
    val bookmarksRepository = ServiceBookmarksRepository()
    private val readingBookmarksRepository = ServiceReadingBookmarksRepository()
    val collectionsRepository = ServiceCollectionsRepository()
    val collectionBookmarksRepository = ServiceCollectionBookmarksRepository()
    val notesRepository = ServiceNotesRepository()
    val readingSessionsRepository = ServiceReadingSessionsRepository()
    private val importRepository = ServiceImportRepository()
    val syncClient = ServiceSynchronizationClient()
    private val database = inMemoryMobileSyncDatabase()
    private val syncStore = SyncStore(database.synced)

    init {
        // The reset is real, over this fixture's database; the fake only adds failures and counts.
        resetRepository.delegate = PersistenceResetRepositoryImpl(database.synced)
    }

    /** Sync state as an earlier sync left it: a token and the account it belongs to. */
    fun seedSyncState() {
        syncStore.token = 77L
        syncStore.account = "alice"
    }

    fun assertSyncStateWiped() {
        assertEquals(0L, syncStore.token, "the sync token")
        assertNull(syncStore.account, "the sync account")
    }

    fun assertSyncStateKept() {
        assertEquals(77L, syncStore.token, "the sync token")
        assertEquals("alice", syncStore.account, "the sync account")
    }
    val authService = AuthService.createWithSessionPublicationGuard(
        authRepository = authRepository,
        sessionPublicationGuard = AuthSessionPublicationGuard {
            !lifecycleStore.snapshot().resetInProgress
        }
    )
    private val pipeline = SyncEnginePipeline(
        bookmarksRepository = bookmarksRepository,
        readingBookmarksRepository = readingBookmarksRepository,
        collectionsRepository = collectionsRepository,
        collectionBookmarksRepository = collectionBookmarksRepository,
        notesRepository = notesRepository,
        readingSessionsRepository = readingSessionsRepository
    )
    val service = createGraph(useRecordingSyncClient).quranDataService

    private fun createGraph(useRecordingSyncClient: Boolean): QuranDataServiceTestGraph {
        val factory =
            if (useRecordingSyncClient) {
                createDynamicGraphFactory<QuranDataServiceTestGraph.Factory>(
                    ServiceSynchronizationClientBindings(syncClient)
                )
            } else {
                createGraphFactory<QuranDataServiceTestGraph.Factory>()
            }
        return factory.create(
            authService = authService,
            pipeline = pipeline,
            environment = SynchronizationEnvironment("https://example.invalid"),
            persistenceResetRepository = resetRepository,
            persistenceImportRepository = importRepository,
            sessionLifecycleCoordinator = lifecycleCoordinator,
            database = database.synced
        )
    }

    suspend fun clearAndJoin() {
        service.clearAndJoin()
        authService.clearAndJoin()
    }

    suspend fun awaitResetInProgress() {
        withContext(Dispatchers.Default) {
            withTimeout(1_000) {
                while (!lifecycleStore.snapshot().resetInProgress) {
                    yield()
                }
            }
        }
    }
}

@DependencyGraph(
    AppScope::class,
    bindingContainers = [QuranDataServiceModule::class],
    excludes = [AuthModule::class, PersistenceModule::class, MobileSyncStorageModule::class]
)
internal interface QuranDataServiceTestGraph {
    val quranDataService: QuranDataService

    @DependencyGraph.Factory
    fun interface Factory {
        fun create(
            @Provides authService: AuthService,
            @Provides pipeline: SyncEnginePipeline,
            @Provides environment: SynchronizationEnvironment,
            @Provides persistenceResetRepository: PersistenceResetRepository,
            @Provides persistenceImportRepository: PersistenceImportRepository,
            @Provides sessionLifecycleCoordinator: SessionLifecycleCoordinator,
            @Provides database: SyncV2Database
        ): QuranDataServiceTestGraph
    }
}

@BindingContainer
private class ServiceSynchronizationClientBindings(
    private val syncClient: ServiceSynchronizationClient
) {
    @Provides
    fun provideQuranDataServiceSynchronizationClientFactory(): QuranDataServiceSynchronizationClientFactory =
        QuranDataServiceSynchronizationClientFactory { _, _, _, _ -> syncClient }
}

private class ServiceAuthRepository(
    private var accessToken: String? = null,
    private var refreshToken: String? = null,
    private var idToken: String? = null,
    private val remoteFailures: List<RemoteLogoutFailure> = emptyList(),
    private val throwOnLogoutTokenCapture: Boolean = false,
    private val throwOnClearLocalSession: Boolean = false,
    private val suspendLogoutTokenCapture: Boolean = false,
    private val blockFirstRefresh: Boolean = false,
    private val blockFirstAuthHeaders: Boolean = false,
    private val remoteLogoutException: Throwable? = null,
    private val onAttemptRemoteLogout: suspend () -> Unit = {}
) : AuthRepository {
    val logoutTokenCaptureStarted = CompletableDeferred<Unit>()
    val logoutTokenCaptureCanFinish = CompletableDeferred<Unit>()
    val firstRefreshStarted = CompletableDeferred<Unit>()
    val firstRefreshCanFinish = CompletableDeferred<Unit>()
    val firstRefreshCancelled = CompletableDeferred<Unit>()
    val firstAuthHeadersStarted = CompletableDeferred<Unit>()
    val firstAuthHeadersCanFinish = CompletableDeferred<Unit>()
    var remoteLogoutAttemptCount = 0
        private set
    val remoteLogoutModes = mutableListOf<RemoteLogoutMode>()
    var loginCalls = 0
        private set
    val loginUiLocales = mutableListOf<List<String>>()
    private var authHeadersCalls = 0

    override suspend fun login(uiLocales: List<String>) {
        loginCalls += 1
        loginUiLocales += uiLocales
        accessToken = "access-token"
    }

    override suspend fun refreshTokensIfNeeded(): Boolean {
        if (blockFirstRefresh) {
            firstRefreshStarted.complete(Unit)
            try {
                firstRefreshCanFinish.await()
            } catch (e: CancellationException) {
                firstRefreshCancelled.complete(Unit)
                throw e
            }
        }
        return accessToken != null
    }

    override suspend fun logout() {
        val failures = attemptRemoteLogout(
            captureLogoutTokenMaterial(),
            RemoteLogoutMode.TOKEN_REVOCATION_ONLY
        )
        if (failures.isNotEmpty()) {
            throw failures.first().exception
        }
        clearLocalSession()
    }

    override suspend fun captureLogoutTokenMaterial(): LogoutTokenMaterial {
        if (suspendLogoutTokenCapture) {
            logoutTokenCaptureStarted.complete(Unit)
            logoutTokenCaptureCanFinish.await()
        }
        if (throwOnLogoutTokenCapture) {
            throw IllegalStateException("token capture failed")
        }
        return LogoutTokenMaterial(refreshToken = refreshToken, idToken = idToken)
    }

    override suspend fun clearLocalSession() {
        if (throwOnClearLocalSession) {
            throw IllegalStateException("local session clear failed")
        }
        accessToken = null
        refreshToken = null
        idToken = null
    }

    override suspend fun attemptRemoteLogout(
        tokenMaterial: LogoutTokenMaterial,
        mode: RemoteLogoutMode
    ): List<RemoteLogoutFailure> {
        remoteLogoutAttemptCount += 1
        remoteLogoutModes += mode
        onAttemptRemoteLogout()
        remoteLogoutException?.let { throw it }
        return remoteFailures
    }

    override suspend fun getAccessToken(): String? = accessToken

    override suspend fun isLoggedIn(): Boolean = accessToken != null

    /** The profile the session publishes; a test changes it to make a refresh publish a different one. */
    var currentUser: UserInfo? = null

    override suspend fun getCurrentUser(): UserInfo? = currentUser

    override suspend fun getAuthHeaders(): Map<String, String> {
        authHeadersCalls += 1
        if (blockFirstAuthHeaders && authHeadersCalls == 1) {
            firstAuthHeadersStarted.complete(Unit)
            withContext(NonCancellable) {
                firstAuthHeadersCanFinish.await()
            }
        }
        return accessToken?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty()
    }
}

private class ServiceSynchronizationClient : SynchronizationClient, AutoCloseable {
    var closeCount = 0
        private set

    override fun close() {
        closeCount += 1
    }

    var localDataUpdatedCount = 0
        private set
    var applicationStartedCount = 0
        private set
    var appForegroundedCount = 0
        private set
    var triggerSyncImmediatelyCount = 0
        private set
    var syncNowCount = 0
        private set
    var signedInCount = 0
        private set
    var sessionRestoredCount = 0
        private set
    var cancelSyncingCount = 0
        private set
    var cancelSyncingAndJoinCount = 0
        private set

    override fun localDataUpdated() {
        localDataUpdatedCount += 1
    }

    override fun appForegrounded() {
        appForegroundedCount += 1
    }

    override fun applicationStarted() {
        applicationStartedCount += 1
    }

    override fun triggerSyncImmediately() {
        triggerSyncImmediatelyCount += 1
    }

    override suspend fun syncNow(): SyncNowResult {
        syncNowCount += 1
        return SyncNowResult.SignedOut
    }

    override fun signedIn() {
        signedInCount += 1
    }

    override fun sessionRestored() {
        sessionRestoredCount += 1
    }

    override suspend fun refreshProfile() = Unit

    override suspend fun closeAndJoin() = Unit

    override fun cancelSyncing() {
        cancelSyncingCount += 1
    }

    var cancelSyncingAndJoinHold: CompletableDeferred<Unit>? = null
    val cancelSyncingAndJoinReached = CompletableDeferred<Unit>()

    override suspend fun cancelSyncingAndJoin() {
        cancelSyncingAndJoinCount += 1
        cancelSyncingAndJoinReached.complete(Unit)
        cancelSyncingAndJoinHold?.await()
    }
}

private class ServiceResetRepository(
    private val failDelete: Boolean = false,
    private var transientDeleteFailures: Int = 0
) : PersistenceResetRepository {
    var deleteAttempts = 0
        private set
    var deleteCount = 0
    var delegate: PersistenceResetRepository? = null

    override fun deleteAllData() {
        deleteAttempts++
        if (failDelete || transientDeleteFailures > 0) {
            if (transientDeleteFailures > 0) transientDeleteFailures--
            throw IllegalStateException("delete failed")
        }
        delegate?.deleteAllData()
        deleteCount++
    }
}

private class ServiceImportRepository : PersistenceImportRepository {
    override suspend fun importData(
        data: PersistenceImportData,
        deleteExisting: Boolean,
        trackHistory: Boolean
    ): PersistenceImportResult =
        PersistenceImportResult(
            bookmarksImported = 0,
            collectionsImported = 0,
            collectionBookmarksImported = 0,
            readingSessionsImported = 0,
            notesImported = 0
        )

}

private data class BookmarkAyahCollectionsReplaceCall(
    val sura: Int,
    val ayah: Int,
    val collectionIds: List<String>,
    val timestamp: PlatformDateTime? = null
)

private class ServiceBookmarksRepository : BookmarksRepository {
    val replaceAyahCalls = mutableListOf<BookmarkAyahCollectionsReplaceCall>()
    var replaceAyahResultChanged = true

    override suspend fun replaceAyahBookmarkCollections(
        sura: Int,
        ayah: Int,
        collectionIds: List<String>
    ): BookmarkCollectionsReplacementResult {
        return replaceAyahBookmarkCollections(sura, ayah, collectionIds, testTimestamp())
    }

    override suspend fun replaceAyahBookmarkCollections(
        sura: Int,
        ayah: Int,
        collectionIds: List<String>,
        timestamp: PlatformDateTime
    ): BookmarkCollectionsReplacementResult {
        replaceAyahCalls += BookmarkAyahCollectionsReplaceCall(sura, ayah, collectionIds, timestamp)
        return BookmarkCollectionsReplacementResult(
            bookmark = if (collectionIds.isEmpty()) {
                null
            } else {
                AyahBookmark(sura, ayah, "bookmark-replaced", timestamp)
            },
            changed = replaceAyahResultChanged
        )
    }

}

private class ServiceReadingBookmarksRepository :
    ReadingBookmarksRepository {
    override suspend fun getReadingBookmarks(mushaf: Mushaf): List<ReadingBookmark> = emptyList()
    override fun getReadingBookmarksFlow(mushaf: Mushaf): Flow<List<ReadingBookmark>> = MutableStateFlow(emptyList())
    override suspend fun setAyahReadingBookmark(
        slot: ReadingBookmarkSlot,
        sura: Int,
        ayah: Int
    ): ReadingBookmark =
        AyahReadingBookmark(sura, ayah, testTimestamp(), "reading-ayah-$slot", slot)
    override suspend fun setAyahReadingBookmark(
        slot: ReadingBookmarkSlot,
        sura: Int,
        ayah: Int,
        timestamp: PlatformDateTime
    ): ReadingBookmark = AyahReadingBookmark(sura, ayah, timestamp, "reading-ayah-$slot", slot)
    override suspend fun setPageReadingBookmark(slot: ReadingBookmarkSlot, page: Int, mushaf: Mushaf): ReadingBookmark =
        PageReadingBookmark(page, mushaf, testTimestamp(), "reading-page-$slot", slot)
    override suspend fun setPageReadingBookmark(
        slot: ReadingBookmarkSlot,
        page: Int,
        mushaf: Mushaf,
        timestamp: PlatformDateTime
    ): ReadingBookmark = PageReadingBookmark(page, mushaf, timestamp, "reading-page-$slot", slot)
    override suspend fun renameReadingBookmark(slot: ReadingBookmarkSlot, name: String?, mushaf: Mushaf): ReadingBookmark =
        EmptyReadingBookmark(slot, name, testTimestamp(), "reading-$slot")
    override suspend fun renameReadingBookmark(
        slot: ReadingBookmarkSlot,
        name: String?,
        mushaf: Mushaf,
        timestamp: PlatformDateTime
    ): ReadingBookmark = EmptyReadingBookmark(slot, name, timestamp, "reading-$slot")
    override suspend fun clearReadingBookmark(slot: ReadingBookmarkSlot): ReadingBookmark =
        EmptyReadingBookmark(slot, null, testTimestamp(), "reading-$slot")
    override suspend fun clearReadingBookmark(
        slot: ReadingBookmarkSlot,
        timestamp: PlatformDateTime
    ): ReadingBookmark =
        EmptyReadingBookmark(slot, null, timestamp, "reading-$slot")
}

private data class CollectionUpdateCall(
    val id: String,
    val name: String,
    val timestamp: PlatformDateTime?
)

private data class CollectionAddCall(
    val name: String,
    val timestamp: PlatformDateTime?
)

private data class CollectionDeleteCall(
    val id: String
)

private data class HighlightSetCall(
    val sura: Int,
    val ayah: Int,
    val color: AyahHighlightColor,
    val timestamp: PlatformDateTime
)

private data class CollectionBookmarkRemoveCall(
    val collectionId: String,
    val bookmarkId: String
)

private data class HighlightDeleteCall(
    val sura: Int,
    val ayah: Int,
    val timestamp: PlatformDateTime? = null
)

private class ServiceCollectionsRepository : CollectionsRepository {
    val addCalls = mutableListOf<CollectionAddCall>()
    val updateCalls = mutableListOf<CollectionUpdateCall>()
    val deleteCalls = mutableListOf<CollectionDeleteCall>()
    val collections = MutableStateFlow<List<Collection>>(emptyList())
    var deleteResult = true

    override suspend fun getAllCollections(): List<Collection> = collections.value
    override suspend fun addCollection(name: String): Collection {
        addCalls += CollectionAddCall(name, null)
        return Collection(name, testTimestamp(), "collection-${addCalls.size}")
    }
    override suspend fun addCollection(
        name: String,
        timestamp: com.quran.shared.persistence.util.PlatformDateTime
    ): Collection {
        addCalls += CollectionAddCall(name, timestamp)
        return Collection(name, timestamp, "collection-${addCalls.size}")
    }
    override suspend fun updateCollection(id: String, name: String): Collection {
        updateCalls += CollectionUpdateCall(id, name, null)
        return Collection(name, testTimestamp(), id)
    }
    override suspend fun updateCollection(
        id: String,
        name: String,
        timestamp: com.quran.shared.persistence.util.PlatformDateTime
    ): Collection {
        updateCalls += CollectionUpdateCall(id, name, timestamp)
        return Collection(name, timestamp, id)
    }
    override suspend fun deleteCollection(id: String): Boolean {
        deleteCalls += CollectionDeleteCall(id)
        return deleteResult
    }
    override fun getCollectionsFlow(): Flow<List<Collection>> = collections
}

private class ServiceCollectionBookmarksRepository :
    CollectionBookmarksRepository {
    val flowRequests = mutableListOf<String>()
    val setHighlightCalls = mutableListOf<HighlightSetCall>()
    val deleteHighlightCalls = mutableListOf<HighlightDeleteCall>()
    var deleteHighlightResult = true
    val removeFromCollectionCalls = mutableListOf<CollectionBookmarkRemoveCall>()
    var removeFromCollectionResult = true
    val deleteHighlightsCalls = mutableListOf<AyahHighlightColor>()
    var deleteHighlightsResult = 0
    val removeAllFromCollectionCalls = mutableListOf<String>()
    var removeAllFromCollectionResult = 0
    val highlights = MutableStateFlow<List<AyahHighlight>>(emptyList())
    private val bookmarksByCollectionId = mutableMapOf<String, MutableStateFlow<List<CollectionAyahBookmark>>>()

    override fun getHighlightsFlow(): Flow<List<AyahHighlight>> = highlights

    override suspend fun setHighlight(
        sura: Int,
        ayah: Int,
        color: AyahHighlightColor,
        timestamp: PlatformDateTime
    ): AyahHighlight {
        setHighlightCalls += HighlightSetCall(sura, ayah, color, timestamp)
        return AyahHighlight(sura, ayah, color, timestamp)
    }

    override suspend fun deleteHighlight(sura: Int, ayah: Int): Boolean =
        deleteHighlight(sura, ayah, testTimestamp())

    override suspend fun deleteHighlight(
        sura: Int,
        ayah: Int,
        timestamp: PlatformDateTime
    ): Boolean {
        deleteHighlightCalls += HighlightDeleteCall(sura, ayah, timestamp)
        return deleteHighlightResult
    }

    override suspend fun deleteHighlights(color: AyahHighlightColor): Int {
        deleteHighlightsCalls += color
        return deleteHighlightsResult
    }

    fun setBookmarksForCollection(collectionId: String, bookmarks: List<CollectionAyahBookmark>) {
        bookmarksFlow(collectionId).value = bookmarks
    }

    override suspend fun getBookmarksForCollection(collectionId: String): List<CollectionAyahBookmark> =
        bookmarksFlow(collectionId).value
    override suspend fun addAyahBookmarkToCollection(
        collectionId: String,
        sura: Int,
        ayah: Int
    ): CollectionAyahBookmark = bookmarkLink(collectionId)
    override suspend fun addAyahBookmarkToCollection(
        collectionId: String,
        sura: Int,
        ayah: Int,
        timestamp: com.quran.shared.persistence.util.PlatformDateTime
    ): CollectionAyahBookmark = bookmarkLink(collectionId)
    override suspend fun removeAyahBookmarkFromCollection(collectionId: String, bookmarkId: String): Boolean {
        removeFromCollectionCalls += CollectionBookmarkRemoveCall(collectionId, bookmarkId)
        return removeFromCollectionResult
    }
    override suspend fun removeAllAyahBookmarksFromCollection(collectionId: String): Int {
        removeAllFromCollectionCalls += collectionId
        return removeAllFromCollectionResult
    }
    override fun getBookmarksForCollectionFlow(collectionId: String): Flow<List<CollectionAyahBookmark>> {
        flowRequests += collectionId
        return bookmarksFlow(collectionId)
    }

    private fun bookmarksFlow(collectionId: String): MutableStateFlow<List<CollectionAyahBookmark>> =
        bookmarksByCollectionId.getOrPut(collectionId) { MutableStateFlow(emptyList()) }
}

private data class NoteDeleteCall(
    val id: String
)

private class ServiceNotesRepository : NotesRepository {
    val deleteCalls = mutableListOf<NoteDeleteCall>()
    var deleteResult = true

    override suspend fun getAllNotes(): List<Note> = emptyList()
    override suspend fun addNote(body: String, startSura: Int, startAyah: Int, endSura: Int, endAyah: Int): Note =
        Note(body, listOf(NoteRange(startSura, startAyah, endSura, endAyah)), testTimestamp(), "note")
    override suspend fun addNote(
        body: String,
        startSura: Int,
        startAyah: Int,
        endSura: Int,
        endAyah: Int,
        timestamp: com.quran.shared.persistence.util.PlatformDateTime
    ): Note = addNote(body, startSura, startAyah, endSura, endAyah)
    override suspend fun updateNote(id: String, body: String): Note = addNote(body, 1, 1, 1, 1)
    override suspend fun updateNote(
        id: String,
        body: String,
        timestamp: com.quran.shared.persistence.util.PlatformDateTime
    ): Note = addNote(body, 1, 1, 1, 1)
    override suspend fun deleteNote(id: String): Boolean {
        deleteCalls += NoteDeleteCall(id)
        return deleteResult
    }
    override fun getNotesFlow(): Flow<List<Note>> = MutableStateFlow(emptyList())
}

private data class ReadingSessionDeleteCall(
    val sura: Int,
    val ayah: Int
)

private class ServiceReadingSessionsRepository : ReadingSessionsRepository {
    val deleteCalls = mutableListOf<ReadingSessionDeleteCall>()
    var deleteResult = true

    override suspend fun getReadingSessions(): List<ReadingSession> = emptyList()
    override suspend fun addReadingSession(sura: Int, ayah: Int): ReadingSession =
        ReadingSession(sura, ayah, testTimestamp(), "reading-session")
    override suspend fun addReadingSession(
        sura: Int,
        ayah: Int,
        timestamp: com.quran.shared.persistence.util.PlatformDateTime
    ): ReadingSession = addReadingSession(sura, ayah)
    override suspend fun updateReadingSession(id: String, sura: Int, ayah: Int): ReadingSession =
        addReadingSession(sura, ayah)
    override suspend fun updateReadingSession(
        id: String,
        sura: Int,
        ayah: Int,
        timestamp: com.quran.shared.persistence.util.PlatformDateTime
    ): ReadingSession = addReadingSession(sura, ayah)
    override fun getReadingSessionsFlow(): Flow<List<ReadingSession>> = MutableStateFlow(emptyList())
    override suspend fun deleteReadingSession(sura: Int, ayah: Int): Boolean {
        deleteCalls += ReadingSessionDeleteCall(sura, ayah)
        return deleteResult
    }
}

private fun bookmarkLink(
    collectionId: String,
    bookmarkId: String = "bookmark",
    bookmarkLastUpdated: PlatformDateTime = testTimestamp(),
    bookmarkAddedDate: PlatformDateTime = bookmarkLastUpdated
): CollectionAyahBookmark =
    CollectionAyahBookmark(
        collectionId = collectionId,
        bookmarkId = bookmarkId,
        sura = 2,
        ayah = 255,
        bookmarkLastUpdated = bookmarkLastUpdated,
        bookmarkAddedDate = bookmarkAddedDate,
        addedToCollectionDate = bookmarkAddedDate
    )

private fun testTimestamp(): com.quran.shared.persistence.util.PlatformDateTime =
    Instant.fromEpochMilliseconds(1).toPlatform()
