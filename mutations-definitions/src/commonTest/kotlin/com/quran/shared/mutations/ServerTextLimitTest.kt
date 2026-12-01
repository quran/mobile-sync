package com.quran.shared.mutations

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerTextLimitTest {

    @Test
    fun `note body limits are measured on the trimmed plain text`() {
        val limit = ServerTextLimit.NOTE_BODY

        assertFalse(limit.accepts("a".repeat(5)))
        assertTrue(limit.accepts("a".repeat(6)))
        assertTrue(limit.accepts("a".repeat(10_000)))
        assertFalse(limit.accepts("a".repeat(10_001)))
        assertFalse(limit.accepts("  Good \n"))
        assertFalse(limit.accepts("a&b<>"), "five characters, however long encoded")
        assertEquals(6, limit.serverLength(" a&<>\"' \n"), "the server validates before encoding")
        assertEquals(10_000, limit.serverLength("a".repeat(9_995) + "&<>\"'"))
        assertTrue(limit.accepts("a".repeat(9_999) + "&"))
        assertFalse(limit.accepts("a".repeat(10_000) + "&"))
    }

    @Test
    fun `collection name limits are measured on the trimmed escaped text`() {
        val limit = ServerTextLimit.COLLECTION_NAME

        assertFalse(limit.accepts(""))
        assertFalse(limit.accepts(" \u3000\uFEFF"))
        assertTrue(limit.accepts("a"))
        assertTrue(limit.accepts("a".repeat(255)))
        assertFalse(limit.accepts("a".repeat(256)))
        assertFalse(limit.accepts("a".repeat(252) + "<"))
        assertTrue(limit.accepts("a".repeat(251) + "<"))
    }

    @Test
    fun `lengths count UTF-16 code units like JavaScript`() {
        assertEquals(2, ServerTextLimit.COLLECTION_NAME.serverLength("🤍"))
    }
}
