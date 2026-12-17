package com.quran.shared.logging

import co.touchlab.kermit.Logger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class MobileSyncLoggingTest {
    private data class Entry(val severity: MobileSyncLogSeverity, val tag: String, val message: String)

    private val entries = mutableListOf<Entry>()

    private fun configure(minSeverity: MobileSyncLogSeverity = MobileSyncLogSeverity.VERBOSE) {
        MobileSyncLogging.configure(
            sink = { severity, tag, message -> entries += Entry(severity, tag, message) },
            minSeverity = minSeverity
        )
    }

    @AfterTest
    fun tearDown() {
        MobileSyncLogging.configure(sink = { _, _, _ -> }, minSeverity = MobileSyncLogSeverity.VERBOSE)
    }

    @Test
    fun `sink receives every severity with its tag`() {
        configure()
        val logger = mobileSyncLogger("NotesSyncAdapter")

        logger.v { "verbose" }
        logger.d { "debug" }
        logger.i { "info" }
        logger.w { "warn" }
        logger.e { "error" }
        logger.a { "assert" }

        assertEquals(
            listOf(
                Entry(MobileSyncLogSeverity.VERBOSE, "NotesSyncAdapter", "verbose"),
                Entry(MobileSyncLogSeverity.DEBUG, "NotesSyncAdapter", "debug"),
                Entry(MobileSyncLogSeverity.INFO, "NotesSyncAdapter", "info"),
                Entry(MobileSyncLogSeverity.WARN, "NotesSyncAdapter", "warn"),
                Entry(MobileSyncLogSeverity.ERROR, "NotesSyncAdapter", "error"),
                Entry(MobileSyncLogSeverity.ASSERT, "NotesSyncAdapter", "assert"),
            ),
            entries
        )
    }

    @Test
    fun `logs below the minimum severity are dropped`() {
        configure(MobileSyncLogSeverity.DEBUG)
        val logger = mobileSyncLogger("PostMutationsRequest")

        logger.v { error("Filtered messages should not be evaluated") }
        logger.d { "Request summary" }

        assertEquals(listOf(Entry(MobileSyncLogSeverity.DEBUG, "PostMutationsRequest", "Request summary")), entries)
    }

    @Test
    fun `a sink configured during message evaluation enforces its own minimum severity`() {
        MobileSyncLogging.configure(sink = { _, _, _ -> }, minSeverity = MobileSyncLogSeverity.DEBUG)
        val logger = mobileSyncLogger("Scheduler")

        logger.d {
            configure(MobileSyncLogSeverity.ERROR)
            "in flight"
        }
        logger.e { "failed" }

        assertEquals(listOf(Entry(MobileSyncLogSeverity.ERROR, "Scheduler", "failed")), entries)
    }

    @Test
    fun `loggers created before configure use the sink`() {
        val logger = mobileSyncLogger("Scheduler")
        configure()

        logger.i { "scheduled" }

        assertEquals(listOf(Entry(MobileSyncLogSeverity.INFO, "Scheduler", "scheduled")), entries)
    }

    @Test
    fun `throwables do not forward messages or stack traces to the sink`() {
        configure(MobileSyncLogSeverity.DEBUG)
        val failure = IllegalStateException("access-token", Exception("nested-secret"))
        failure.addSuppressed(Exception("suppressed-secret"))

        mobileSyncLogger("QuranDataService").e(failure) { "Logout failed" }

        assertEquals(
            listOf(Entry(MobileSyncLogSeverity.ERROR, "QuranDataService", "Logout failed (IllegalStateException)")),
            entries
        )
    }

    @Test
    fun `configuring mobile sync leaves other Kermit logs out of the sink`() {
        val writers = Logger.config.logWriterList
        val severity = Logger.config.minSeverity
        configure(MobileSyncLogSeverity.DEBUG)

        Logger.withTag("OtherLibrary").i { "Unrelated message" }

        assertEquals(emptyList(), entries)
        assertEquals(writers, Logger.config.logWriterList)
        assertEquals(severity, Logger.config.minSeverity)
    }
}
