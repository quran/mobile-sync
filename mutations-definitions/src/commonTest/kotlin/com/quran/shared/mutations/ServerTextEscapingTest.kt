package com.quran.shared.mutations

import kotlin.test.Test
import kotlin.test.assertEquals

class ServerTextEscapingTest {

    @Test
    fun `collection names escape only ampersands and angle brackets`() {
        assertEquals("Tom &amp; Jerry", "Tom & Jerry".escapeServerText())
        assertEquals("a &lt; b", "a < b".escapeServerText())
        assertEquals("&lt;b&gt;bold&lt;/b&gt;", "<b>bold</b>".escapeServerText())
        assertEquals("&amp;amp;", "&amp;".escapeServerText())
        assertEquals("\"quoted\" it's", "\"quoted\" it's".escapeServerText())
    }

    @Test
    fun `collection name decoding is a single pass`() {
        assertEquals("&lt;", "&amp;lt;".unescapeServerText())
        assertEquals("&amp;", "&amp;amp;".unescapeServerText())
        assertEquals("x<y & z>", "x&lt;y &amp; z&gt;".unescapeServerText())
    }

    @Test
    fun `collection names survive an encode and decode round trip`() {
        listOf(
            "Tom & Jerry",
            "a < b",
            "x<y",
            "<b>bold</b>",
            "&amp;",
            "&amp;lt;",
            "&lt;already escaped&gt;",
            "قل هو الله أحد — النصر والاستغفار",
            "Reflect 🤍✨",
            "first line\nsecond line\n\nfourth",
            "system:highlights:blue"
        ).forEach { text ->
            assertEquals(text, text.escapeServerText().unescapeServerText())
        }
    }

    @Test
    fun `note bodies decode exactly the entities lodash escape writes`() {
        assertEquals("\"hi\" 'x'", "&quot;hi&quot; &#39;x&#39;".unescapeNoteBody())
        assertEquals("Tom & Jerry <3 > 2", "Tom &amp; Jerry &lt;3 &gt; 2".unescapeNoteBody())
        assertEquals("&apos; &#34; &nbsp; &copy; &#x27; &QUOT; &amp", "&apos; &#34; &nbsp; &copy; &#x27; &QUOT; &amp".unescapeNoteBody())
    }

    @Test
    fun `note body decoding is a single pass`() {
        assertEquals("&lt;", "&amp;lt;".unescapeNoteBody())
        assertEquals("&quot;", "&amp;quot;".unescapeNoteBody())
        assertEquals("&#39;", "&amp;#39;".unescapeNoteBody())
        assertEquals("&amp;", "&amp;amp;".unescapeNoteBody())
    }

    @Test
    fun `older note bodies escaped only for ampersands and angle brackets decode unchanged`() {
        assertEquals("x<y & \"q\" it's", "x&lt;y &amp; \"q\" it's".unescapeNoteBody())
    }
}
