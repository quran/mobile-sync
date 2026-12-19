package com.quran.shared.logging

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.LoggerConfig
import co.touchlab.kermit.Severity
import co.touchlab.kermit.platformLogWriter
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.native.HiddenFromObjC

enum class MobileSyncLogSeverity {
    VERBOSE,
    DEBUG,
    INFO,
    WARN,
    ERROR,
    ASSERT
}

/** Independent of severity. Only FULL permits user content in diagnostics. */
enum class MobileSyncLogDetail {
    SAFE,
    FULL
}

/**
 * Receives diagnostics, possibly from several threads at once. A private FULL sink should write
 * complete messages, including large mutation batches. If the sink throws an exception, the
 * record is dropped. Cancellation still propagates.
 */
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

// Read the frames directly. stackTraceToString() includes unfiltered messages and suppressed errors.
internal expect fun Throwable.diagnosticFrames(): Sequence<String>

/**
 * Opt in at sync and database failure sites only. Never pass an authentication failure or HTTP
 * response here. The HTTP logger can filter those using the credentials for the original call.
 */
@HiddenFromObjC
fun Logger.logFailureDetails(failure: Throwable) {
    fullDebugWriter()?.logDetails(tag) {
        val redaction = DiagnosticRedaction()
        val seen = mutableSetOf<Throwable>()
        buildString {
            // Match the depth checked for auth and HTTP failures by SyncClient.
            for (error in generateSequence(failure) { it.cause }.take(16)) {
                if (!seen.add(error)) break
                if (error !== failure) appendLine().append("Caused by: ")
                append(error::class.simpleName)
                // Decoder messages may repeat the response after the explanation.
                val message = error.message?.substringBefore("JSON input:")?.trim()?.take(1_024)
                if (!message.isNullOrEmpty()) append(": ").append(redaction.text(message))
                error.diagnosticFrames().forEach { appendLine().append("    at ").append(it) }
            }
        }
    }
}

/** Until [configure] is called, only SAFE diagnostics go to the platform log. */
object MobileSyncLogging {
    /**
     * Sends only Mobile Sync logs at [minSeverity] or above to [sink], including from existing clients.
     * Each sink enforces its own threshold even when reconfigured while a message is being built.
     * Always selects SAFE, including when ending a FULL recording.
     * Call before graph creation to capture startup. The host's Kermit configuration is unaffected.
     */
    fun configure(sink: MobileSyncLogSink, minSeverity: MobileSyncLogSeverity) {
        configure(sink, minSeverity, MobileSyncLogDetail.SAFE)
    }

    /**
     * FULL adds sync payloads, selected profile fields, OAuth errors and failure details at DEBUG.
     * This includes note bodies. Use only with consent and a private sink.
     * Reconfiguring does not wait for in-flight writes to the previous sink.
     */
    fun configure(sink: MobileSyncLogSink, minSeverity: MobileSyncLogSeverity, detail: MobileSyncLogDetail) {
        val writer = DiagnosticLogWriter(minSeverity.toKermitSeverity(), detail) { severity, tag, message ->
            sink.log(severity.toMobileSyncLogSeverity(), tag, message)
        }
        DiagnosticLogConfig.logWriterList = listOf(writer)
    }
}

internal class DiagnosticLogWriter(
    val minSeverity: Severity,
    val detail: MobileSyncLogDetail = MobileSyncLogDetail.SAFE,
    private val emit: (severity: Severity, tag: String, message: String) -> Unit
) : LogWriter() {
    // Never send a private message through Kermit's mutable routing. A new recording can begin
    // while a request is in flight or while a large response is being formatted.
    inline fun whileRecording(block: () -> Unit) = tryLog {
        if (this === fullDebugWriter()) block()
    }

    inline fun logDetails(tag: String, message: () -> String?) = whileRecording {
        val text = message() ?: return@whileRecording
        if (this === fullDebugWriter()) emit(Severity.Debug, tag, text)
    }

    // Kermit checks the config before evaluating the message, then selects a writer afterward.
    override fun isLoggable(tag: String, severity: Severity): Boolean = severity >= minSeverity

    override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) = tryLog {
        // Exception messages, causes and suppressed exceptions may contain credentials or user text.
        val text = throwable?.let { "$message (${it::class.simpleName})" } ?: message
        emit(severity, tag, text)
    }

    private inline fun tryLog(write: () -> Unit) {
        try {
            write()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // A formatter or sink failure must not fail the operation being logged.
        }
    }
}

internal fun fullDebugWriter(): DiagnosticLogWriter? = DiagnosticLogConfig.logWriterList.single()
    .takeIf { it.detail == MobileSyncLogDetail.FULL && it.minSeverity <= Severity.Debug }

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
