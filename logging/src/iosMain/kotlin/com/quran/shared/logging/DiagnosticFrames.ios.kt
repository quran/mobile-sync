package com.quran.shared.logging

import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class)
internal actual fun Throwable.diagnosticFrames(): Sequence<String> = getStackTrace().asSequence()
