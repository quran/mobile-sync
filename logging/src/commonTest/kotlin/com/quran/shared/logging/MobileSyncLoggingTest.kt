package com.quran.shared.logging

import co.touchlab.kermit.Logger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
    fun `ordinary logger calls never forward exception messages causes or suppressed exceptions`() {
        val failure = IllegalStateException("access-token", Exception("nested-secret"))
        failure.addSuppressed(Exception("suppressed-secret"))

        for (detail in MobileSyncLogDetail.entries) {
            entries.clear()
            MobileSyncLogging.configure(
                sink = { severity, tag, message -> entries += Entry(severity, tag, message) },
                minSeverity = MobileSyncLogSeverity.DEBUG,
                detail = detail
            )
            mobileSyncLogger("QuranDataService").e(failure) { "Logout failed" }

            assertEquals(
                listOf(Entry(MobileSyncLogSeverity.ERROR, "QuranDataService", "Logout failed (IllegalStateException)")),
                entries
            )
        }
    }

    @Test
    fun `full debug includes the filtered cause chain and stack frames without suppressed errors`() {
        val logger = mobileSyncLogger("SyncClient")
        val cause = IllegalArgumentException("database locked", Exception("Authorization: Bearer private-access"))
        val failure = IllegalStateException("write failed", cause)
        failure.addSuppressed(Exception("private-suppressed"))
        val sink = MobileSyncLogSink { severity, tag, message -> entries += Entry(severity, tag, message) }
        MobileSyncLogging.configure(sink, MobileSyncLogSeverity.DEBUG)
        logger.logFailureDetails(failure)
        MobileSyncLogging.configure(sink, MobileSyncLogSeverity.INFO, MobileSyncLogDetail.FULL)
        logger.logFailureDetails(failure)
        assertTrue(entries.isEmpty())

        MobileSyncLogging.configure(sink, MobileSyncLogSeverity.DEBUG, MobileSyncLogDetail.FULL)
        logger.logFailureDetails(failure)
        val entry = entries.single()
        assertEquals("SyncClient", entry.tag)
        assertEquals(MobileSyncLogSeverity.DEBUG, entry.severity)
        assertTrue(entry.message.startsWith("IllegalStateException: write failed"))
        assertTrue("Caused by: IllegalArgumentException: database locked" in entry.message)
        assertTrue("Caused by: Exception: [redacted]" in entry.message)
        for (part in entry.message.split("Caused by: ")) {
            assertTrue(part.lines().any { it.trimStart().startsWith("at ") }, part)
        }

        val decoder = Exception("Unexpected data\nJSON input: private-response\n  at private-location")
        logger.logFailureDetails(Exception("Decoding failed", decoder))
        assertFalse(entries.any { "private-" in it.message })
    }

    @Test
    fun `logging failures drop the record and cancellation still propagates`() {
        MobileSyncLogging.configure(
            sink = { _, _, _ -> error("Recording closed") },
            minSeverity = MobileSyncLogSeverity.DEBUG,
            detail = MobileSyncLogDetail.FULL
        )
        mobileSyncLogger("SyncHttp").i { "summary" }
        val writer = checkNotNull(fullDebugWriter())
        writer.logDetails("SyncHttp") { error("Formatting failed") }
        assertFailsWith<CancellationException> {
            writer.logDetails("SyncHttp") { throw CancellationException() }
        }
    }

    @Test
    fun `reconfiguring during formatting discards the private message even for a new full recording`() {
        val sink = MobileSyncLogSink { severity, tag, message -> entries += Entry(severity, tag, message) }
        MobileSyncLogging.configure(sink, MobileSyncLogSeverity.DEBUG, MobileSyncLogDetail.FULL)
        val writer = checkNotNull(fullDebugWriter())
        writer.logDetails("SyncHttp") {
            MobileSyncLogging.configure(sink, MobileSyncLogSeverity.DEBUG, MobileSyncLogDetail.FULL)
            "private"
        }
        assertEquals(emptyList(), entries)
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
