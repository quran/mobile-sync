package com.quran.shared.logging

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.LoggerConfig
import co.touchlab.kermit.Severity
import co.touchlab.kermit.platformLogWriter
import kotlin.concurrent.Volatile
import kotlin.native.HiddenFromObjC

enum class MobileSyncLogSeverity {
    VERBOSE,
    DEBUG,
    INFO,
    WARN,
    ERROR,
    ASSERT
}

/** Receives Mobile Sync diagnostics, possibly from several threads at once. */
fun interface MobileSyncLogSink {
    fun log(severity: MobileSyncLogSeverity, tag: String, message: String)
}

// A process-wide Kermit writer would also collect arbitrary messages from the host and other libraries.
private object DiagnosticLogConfig : LoggerConfig {
    private val platform = platformLogWriter()

    @Volatile
    override var logWriterList = listOf(DiagnosticLogWriter(Severity.Verbose) { severity, tag, message ->
        platform.log(severity, message, tag)
    })

    override val minSeverity: Severity get() = logWriterList.single().minSeverity
}

/** For Mobile Sync modules only. Use a fixed tag and keep private values out of messages at the source. */
@HiddenFromObjC
fun mobileSyncLogger(tag: String): Logger = Logger(DiagnosticLogConfig, tag)

/** Chooses where Mobile Sync logs go. Until [configure] is called, they go to the platform log. */
object MobileSyncLogging {
    /**
     * Sends only Mobile Sync logs at [minSeverity] or above to [sink], including from existing clients.
     * Each sink enforces its own threshold even when reconfigured while a message is being built.
     * Debug and verbose add operational detail without enabling HTTP headers, bodies or user content.
     * Call before graph creation to capture startup. The host's Kermit configuration is unaffected.
     */
    fun configure(sink: MobileSyncLogSink, minSeverity: MobileSyncLogSeverity) {
        val writer = DiagnosticLogWriter(minSeverity.toKermitSeverity()) { severity, tag, message ->
            sink.log(severity.toMobileSyncLogSeverity(), tag, message)
        }
        DiagnosticLogConfig.logWriterList = listOf(writer)
    }
}

private class DiagnosticLogWriter(
    val minSeverity: Severity,
    private val emit: (severity: Severity, tag: String, message: String) -> Unit
) : LogWriter() {
    // Kermit checks the config before evaluating the message, then selects a writer afterward.
    override fun isLoggable(tag: String, severity: Severity): Boolean = severity >= minSeverity

    override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
        // Exception messages, causes and suppressed exceptions may contain credentials or user text.
        val text = throwable?.let { "$message (${it::class.simpleName})" } ?: message
        emit(severity, tag, text)
    }
}

private fun Severity.toMobileSyncLogSeverity(): MobileSyncLogSeverity = when (this) {
    Severity.Verbose -> MobileSyncLogSeverity.VERBOSE
    Severity.Debug -> MobileSyncLogSeverity.DEBUG
    Severity.Info -> MobileSyncLogSeverity.INFO
    Severity.Warn -> MobileSyncLogSeverity.WARN
    Severity.Error -> MobileSyncLogSeverity.ERROR
    Severity.Assert -> MobileSyncLogSeverity.ASSERT
}

private fun MobileSyncLogSeverity.toKermitSeverity(): Severity = when (this) {
    MobileSyncLogSeverity.VERBOSE -> Severity.Verbose
    MobileSyncLogSeverity.DEBUG -> Severity.Debug
    MobileSyncLogSeverity.INFO -> Severity.Info
    MobileSyncLogSeverity.WARN -> Severity.Warn
    MobileSyncLogSeverity.ERROR -> Severity.Error
    MobileSyncLogSeverity.ASSERT -> Severity.Assert
}
