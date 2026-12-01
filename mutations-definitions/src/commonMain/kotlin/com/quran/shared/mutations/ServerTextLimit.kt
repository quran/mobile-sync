package com.quran.shared.mutations

/**
 * The server's length limits, in UTF-16 code units on the trimmed text. A note body is measured as plain text, before
 * the server encodes it; a collection name after sanitize-html escapes it ([escapeServerText]).
 */
enum class ServerTextLimit(val minLength: Int, val maxLength: Int, private val measuredEscaped: Boolean) {
    NOTE_BODY(minLength = 6, maxLength = 10_000, measuredEscaped = false),
    COLLECTION_NAME(minLength = 1, maxLength = 255, measuredEscaped = true);

    fun serverLength(text: String): Int {
        val trimmed = text.trimLikeServer()
        return if (measuredEscaped) trimmed.escapeServerText().length else trimmed.length
    }

    fun accepts(text: String): Boolean = serverLength(text) in minLength..maxLength
}
