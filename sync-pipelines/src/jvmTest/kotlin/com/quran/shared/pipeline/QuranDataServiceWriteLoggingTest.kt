package com.quran.shared.pipeline

import com.quran.shared.auth.service.AuthService
import com.quran.shared.logging.MobileSyncLogDetail
import com.quran.shared.logging.MobileSyncLogSeverity
import com.quran.shared.logging.MobileSyncLogging
import com.quran.shared.persistence.DuplicateCollectionNameException
import com.quran.shared.persistence.MobileSyncDatabase
import com.quran.shared.persistence.TextLengthLimitException
import com.quran.shared.persistence.repository.PersistenceResetRepositoryImpl
import com.quran.shared.persistence.repository.bookmark.repository.BookmarksRepositoryImpl
import com.quran.shared.persistence.repository.collection.repository.CollectionsRepositoryImpl
import com.quran.shared.persistence.repository.collectionbookmark.repository.CollectionBookmarksRepositoryImpl
import com.quran.shared.persistence.repository.importdata.PersistenceImportRepositoryImpl
import com.quran.shared.persistence.repository.note.repository.NotesRepositoryImpl
import com.quran.shared.persistence.repository.readingbookmark.repository.ReadingBookmarksRepositoryImpl
import com.quran.shared.persistence.repository.readingsession.repository.ReadingSessionsRepositoryImpl
import com.russhwolf.settings.MapSettings
import com.russhwolf.settings.coroutines.toSuspendSettings
import dev.zacsweers.metro.createDynamicGraphFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QuranDataServiceWriteLoggingTest {
    private data class Entry(val severity: MobileSyncLogSeverity, val message: String)

    private val entries = mutableListOf<Entry>()
    private val dispatcher = StandardTestDispatcher()
    private val syncClient = ImportSyncClientSpy()
    private lateinit var database: MobileSyncDatabase
    private lateinit var authService: AuthService
    private lateinit var service: QuranDataService

    @BeforeTest
    fun setUp() {
        MobileSyncLogging.configure(
            sink = { severity, _, message -> synchronized(entries) { entries += Entry(severity, message) } },
            minSeverity = MobileSyncLogSeverity.DEBUG
        )
        Dispatchers.setMain(dispatcher)
        database = inMemoryMobileSyncDatabase()
        val synced = database.synced
        authService = AuthService(LoggedOutAuthRepository())
        val pipeline = SyncEnginePipeline(
            bookmarksRepository = BookmarksRepositoryImpl(synced),
            readingBookmarksRepository = ReadingBookmarksRepositoryImpl(synced),
            collectionsRepository = CollectionsRepositoryImpl(synced),
            collectionBookmarksRepository = CollectionBookmarksRepositoryImpl(synced),
            notesRepository = NotesRepositoryImpl(synced),
            readingSessionsRepository = ReadingSessionsRepositoryImpl(synced)
        )
        val bindings = ImportSyncBindings(syncClient)
        service = createDynamicGraphFactory<QuranDataServiceTestGraph.Factory>(bindings)
            .create(
                authService = authService,
                pipeline = pipeline,
                environment = SynchronizationEnvironment("https://example.invalid"),
                persistenceResetRepository = PersistenceResetRepositoryImpl(synced),
                persistenceImportRepository = PersistenceImportRepositoryImpl(database.quran, synced),
                sessionLifecycleCoordinator = SessionLifecycleCoordinator(
                    SettingsSessionLifecycleStateStore(MapSettings().toSuspendSettings())
                ),
                database = synced
            ).quranDataService
    }

    @AfterTest
    fun tearDown() {
        MobileSyncLogging.configure({ _, _, _ -> }, MobileSyncLogSeverity.VERBOSE)
        runTest(dispatcher) {
            service.clearAndJoin()
            authService.clearAndJoin()
        }
        database.driver.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `a note too short logs at info without the throwable or its text`() = runTest(dispatcher) {
        assertFailsWith<TextLengthLimitException> { service.addNote("Zq9x", 2, 255, 2, 255) }

        val entry = failure("Failed to add note")
        assertEquals(Entry(MobileSyncLogSeverity.INFO, "Failed to add note: TextLengthLimitException"), entry)
        assertFalse(logged().any { "Zq9x" in it.message })
    }

    @Test
    fun `renaming a collection to a taken name logs at info`() = runTest(dispatcher) {
        service.addCollection("Tafsir")
        val other = service.addCollection("Memorize")

        assertFailsWith<DuplicateCollectionNameException> { service.updateCollection(other.id, "tafsir") }

        val entry = failure("Failed to update collection")
        assertEquals(MobileSyncLogSeverity.INFO, entry.severity)
        assertFalse(logged().any { "Tafsir" in it.message || "tafsir" in it.message })
    }

    @Test
    fun `adding a collection with a taken name logs at info and triggers no sync`() = runTest(dispatcher) {
        service.addCollection("Tafsir")
        val syncsAfterFirstAdd = syncClient.localDataUpdatedCount
        assertEquals(1, syncsAfterFirstAdd, "the first add syncs")

        val error = assertFailsWith<DuplicateCollectionNameException> { service.addCollection(" tafsir ") }

        assertEquals("Tafsir", error.name)
        val entry = failure("Failed to add collection")
        assertEquals(MobileSyncLogSeverity.INFO, entry.severity)
        assertFalse(logged().any { "Tafsir" in it.message || "tafsir" in it.message })
        assertEquals(syncsAfterFirstAdd, syncClient.localDataUpdatedCount)
        val names = service.collectionsWithBookmarks.first().map { it.collection }.filterNot { it.isDefault }.map { it.name }
        assertEquals(listOf("Tafsir"), names)
    }

    @Test
    fun `a failed database write adds a stack trace only in full debug`() = runTest(dispatcher) {
        service.awaitInitialization()
        database.driver.close()

        val thrown = assertFailsWith<Exception> { service.addNote("A reflection on mercy", 2, 255, 2, 255) }

        assertEquals(Entry(MobileSyncLogSeverity.ERROR, "Failed to add note: ${thrown::class.simpleName}"), failure("Failed to add note"))
        assertFalse(logged().any { it.message.startsWith("${thrown::class.simpleName}:") })

        MobileSyncLogging.configure(
            sink = { severity, _, message -> synchronized(entries) { entries += Entry(severity, message) } },
            minSeverity = MobileSyncLogSeverity.DEBUG,
            detail = MobileSyncLogDetail.FULL
        )
        val again = assertFailsWith<Exception> { service.addNote("A reflection on mercy", 2, 255, 2, 255) }
        assertEquals(thrown::class, again::class)
        val trace = logged().single { it.severity == MobileSyncLogSeverity.DEBUG && it.message.startsWith("${again::class.simpleName}:") }
        assertTrue(again.stackTrace.first().toString() in trace.message, trace.message)
    }

    private fun logged(): List<Entry> = synchronized(entries) { entries.toList() }

    private fun failure(message: String): Entry = logged().single { it.message.startsWith(message) }
}
