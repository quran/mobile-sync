package com.quran.shared.pipeline.integration.server

/**
 * The backend's `noteInputBodyValidator` (`validators/note-body.ts`), used by the notes REST API and by `POST /v1/sync`
 * note creates and updates: the body is plain text, trimmed with JavaScript's `trim()`, checked at 6 to 10,000 UTF-16
 * code units, then encoded with lodash `escape`, which is how it is stored and returned (GET included). No tags are
 * stripped, unlike collection names' [htmlStrip].
 */
internal fun noteInputBody(value: String): String {
    val body = value.jsTrim()
    if (body.length < 6) throw validationError("\"body\" length must be at least 6 characters long")
    if (body.length > 10_000) throw validationError("\"body\" length must be less than or equal to 10000 characters long")
    return lodashEscape(body)
}

/** lodash `escape`: `&`, `<`, `>`, `"` and `'` become `&amp;`, `&lt;`, `&gt;`, `&quot;` and `&#39;`. */
internal fun lodashEscape(text: String): String = buildString(text.length) {
    text.forEach { c ->
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(c)
        }
    }
}

/** lodash `unescape`: the five entities [lodashEscape] writes, in one pass; anything else stays as it is. */
internal fun lodashUnescape(text: String): String = LODASH_ENTITY.replace(text) {
    when (it.value) {
        "&amp;" -> "&"
        "&lt;" -> "<"
        "&gt;" -> ">"
        "&quot;" -> "\""
        else -> "'"
    }
}

private val LODASH_ENTITY = Regex("&(?:amp|lt|gt|quot|#39);")
