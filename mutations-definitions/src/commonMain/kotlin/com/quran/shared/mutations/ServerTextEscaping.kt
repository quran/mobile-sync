package com.quran.shared.mutations

/**
 * Collection names: mirrors the server's sanitize-html text escaping (`&`, `<` and `>` only), so it stores exactly what
 * this device sent. Note bodies are sent as plain text instead; see [unescapeNoteBody].
 */
fun String.escapeServerText(): String = buildString(length) {
    for (character in this@escapeServerText) {
        when (character) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(character)
        }
    }
}

/** Reverses [escapeServerText] in a single pass, so `&amp;lt;` becomes `&lt;` rather than `<`. */
fun String.unescapeServerText(): String = SERVER_TEXT_ENTITY.replace(this) { match ->
    when (match.groupValues[1]) {
        "amp" -> "&"
        "lt" -> "<"
        else -> ">"
    }
}

private val SERVER_TEXT_ENTITY = Regex("&(amp|lt|gt);")

/**
 * Decodes a note body the server returns. The server takes note bodies as plain text, trims and length-checks them,
 * then encodes them once with lodash `escape` (`&`, `<`, `>`, `"`, `'` become `&amp;`, `&lt;`, `&gt;`, `&quot;`,
 * `&#39;`), which is how they are stored and returned. This is lodash `unescape`: those five entities only, in a single
 * pass, so `&amp;lt;` becomes `&lt;` rather than `<`. Clients send the decoded text back as is, never escaped.
 */
fun String.unescapeNoteBody(): String = NOTE_BODY_ENTITY.replace(this) { match ->
    when (match.groupValues[1]) {
        "amp" -> "&"
        "lt" -> "<"
        "gt" -> ">"
        "quot" -> "\""
        "#39" -> "'"
        else -> match.value
    }
}

private val NOTE_BODY_ENTITY = Regex("&(amp|lt|gt|quot|#39);")
