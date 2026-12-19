package com.quran.shared.logging

internal actual fun Throwable.diagnosticFrames(): Sequence<String> = stackTrace.asSequence().map { it.toString() }
