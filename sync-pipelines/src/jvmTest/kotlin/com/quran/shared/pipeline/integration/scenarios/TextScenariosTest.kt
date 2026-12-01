package com.quran.shared.pipeline.integration.scenarios

import com.quran.shared.persistence.DuplicateCollectionNameException
import com.quran.shared.persistence.TextLengthBound
import com.quran.shared.persistence.TextLengthField
import com.quran.shared.persistence.TextLengthLimitException
import com.quran.shared.persistence.model.Mushaf
import com.quran.shared.persistence.model.ReadingBookmarkSlot
import com.quran.shared.pipeline.integration.SyncDevice
import com.quran.shared.pipeline.integration.SyncScenario
import com.quran.shared.pipeline.integration.assertSucceeded
import com.quran.shared.pipeline.integration.server.ClientTimes
import com.quran.shared.pipeline.integration.syncScenario
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Text handling. Note bodies are sent as plain text and stored lodash-escaped once (`noteInputBodyValidator`);
 * collection names go through sanitize-html. The fake's `htmlStrip` is a model of sanitize-html that has not been
 * checked against the real library; expectations that depend on it are marked.
 */
class TextScenariosTest {

    @Test
    fun `TXT-01 note text with quotes, markup and entity-like text round-trips exactly`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        val typed = "x<y & a>b <b>tag</b> \"q\" it's &lt; &amp;quot;"

        phone.data.addNote(typed, 1, 1, 1, 7)
        assertSucceeded(phone.syncNow())
        assertSucceeded(tablet.syncNow())

        assertEquals(
            listOf("x&lt;y &amp; a&gt;b &lt;b&gt;tag&lt;/b&gt; &quot;q&quot; it&#39;s &amp;lt; &amp;amp;quot;"),
            server.state(ALICE).notes.map { it.body },
            "sent as plain text, encoded once by the server"
        )
        assertEquals(listOf(typed), phone.noteBodies())
        assertEquals(listOf(typed), tablet.noteBodies())
        listOf(phone, tablet).forEach { device ->
            val run = device.syncNow()
            assertSucceeded(run)
            assertEquals(0, run.posts, "${device.name} pushed again")
        }
    }

    @Test
    fun `TXT-03 whitespace is trimmed like the server, with no re-push`() = syncScenario {
        val (phone) = signedIn("phone")

        phone.data.addNote("\n  Patience is light \t", 2, 153, 2, 153)

        assertEquals(listOf("Patience is light"), phone.noteBodies(), "trimmed locally")
        val runs = listOf(phone.syncNow(), phone.syncNow())
        runs.forEach(::assertSucceeded)
        assertEquals(listOf("Patience is light"), server.state(ALICE).notes.map { it.body })
        assertEquals(1, runs.flatMap { it.accepted }.of("NOTE").size, "NOTE mutations across both syncs")
        assertEquals(listOf("Patience is light"), phone.noteBodies())
    }

    @Test
    fun `TXT-06 collection names escape and round-trip`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")

        phone.data.addCollection("Q&A <Tafsir>")
        assertSucceeded(phone.syncNow())
        assertSucceeded(tablet.syncNow())

        // unverified vs sanitize-html: "<Tafsir>" in the client's escaped form is text, not a tag.
        assertEquals(listOf("Q&amp;A &lt;Tafsir&gt;"), server.state(ALICE).collections.map { it.name })
        assertEquals(listOf("Q&A <Tafsir>"), phone.collectionNames())
        assertEquals(listOf("Q&A <Tafsir>"), tablet.collectionNames())
        assertEquals(emptyList(), server.requests.filter { it.status == 409 }, "no 409")
        val again = phone.syncNow()
        assertSucceeded(again)
        assertEquals(0, again.posts, "no re-push")
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `TXT-02 web input with HTML tags is kept as text`() = syncScenario {
        val (phone) = signedIn("phone")

        web(ALICE).createNote("<b>bold</b> text", "2:255-2:255")
        val runs = listOf(phone.syncNow(), phone.syncNow())

        runs.forEach(::assertSucceeded)
        assertEquals(listOf("&lt;b&gt;bold&lt;/b&gt; text"), server.state(ALICE).notes.map { it.body }, "stored encoded")
        assertEquals(listOf("<b>bold</b> text"), phone.noteBodies())
        assertEquals(0, runs.sumOf { it.posts }, "nothing pushed back")
        assertConverged(ALICE, phone)
    }

    @Test
    fun `TXT-12 quotes in a web note show as typed, and an edit on the phone is encoded once`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        web(ALICE).createNote("\"hi\" 'x' & <y>", "2:255-2:255")
        syncAll(phone, tablet).forEach(::assertSucceeded)
        assertEquals(listOf("&quot;hi&quot; &#39;x&#39; &amp; &lt;y&gt;"), server.state(ALICE).notes.map { it.body })
        assertEquals(listOf("\"hi\" 'x' & <y>"), phone.noteBodies())

        phone.data.updateNote(phone.note("\"hi\" 'x' & <y>").id, "\"hi\" 'x' & <y> &quot;")
        syncAll(phone, tablet).forEach(::assertSucceeded)

        assertEquals(listOf("&quot;hi&quot; &#39;x&#39; &amp; &lt;y&gt; &amp;quot;"), server.state(ALICE).notes.map { it.body })
        listOf(phone, tablet).forEach { device ->
            assertEquals(listOf("\"hi\" 'x' & <y> &quot;"), device.noteBodies(), device.name)
            val run = device.syncNow()
            assertSucceeded(run)
            assertEquals(0, run.posts, "${device.name} pushed again")
        }
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `TXT-04 note length limits are enforced locally on the plain text, as the server checks before encoding`() = syncScenario {
        val (phone) = signedIn("phone")

        val tooShort = assertFailsWith<TextLengthLimitException> { phone.data.addNote("<&\"'>", 1, 1, 1, 1) }
        val tooLong = assertFailsWith<TextLengthLimitException> { phone.data.addNote("a".repeat(10_000) + "&", 1, 2, 1, 2) }
        phone.data.addNote("b".repeat(9_999) + "&", 1, 3, 1, 3)

        assertEquals(listOf(TextLengthField.NOTE_BODY, TextLengthBound.TOO_SHORT, 6, 5), tooShort.parts())
        assertEquals(listOf(TextLengthField.NOTE_BODY, TextLengthBound.TOO_LONG, 10_000, 10_001), tooLong.parts())
        assertSucceeded(phone.syncNow())
        assertEquals(listOf(10_004), server.state(ALICE).notes.map { it.body.length }, "stored encoded")
        assertConverged(ALICE, phone)
    }

    @Test
    fun `TXT-05 length is counted in UTF-16 units like JavaScript`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        val emoji = "😀😀😀"
        val arabic = "بِسْمِ ٱللَّهِ ٱلرَّحْمَٰنِ ٱلرَّحِيمِ"

        phone.data.addNote(emoji, 1, 1, 1, 1)
        phone.data.addNote(arabic, 1, 1, 1, 7)
        assertSucceeded(phone.syncNow())
        assertSucceeded(tablet.syncNow())

        assertEquals(listOf(arabic, emoji).sorted(), server.state(ALICE).notes.map { it.body }.sorted())
        assertEquals(listOf(arabic, emoji).sorted(), tablet.noteBodies())
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `TXT-07 collection name limits`() = syncScenario {
        val (phone) = signedIn("phone")
        val longest = "N".repeat(255)

        val empty = assertFailsWith<TextLengthLimitException> { phone.data.addCollection("") }
        val spaces = assertFailsWith<TextLengthLimitException> { phone.data.addCollection("   ") }
        val escaped = assertFailsWith<TextLengthLimitException> { phone.data.addCollection("&".repeat(52)) }
        phone.data.addCollection(longest)

        assertEquals(listOf(TextLengthField.COLLECTION_NAME, TextLengthBound.TOO_SHORT, 1, 0), empty.parts())
        assertEquals(listOf(TextLengthField.COLLECTION_NAME, TextLengthBound.TOO_SHORT, 1, 0), spaces.parts())
        assertEquals(listOf(TextLengthField.COLLECTION_NAME, TextLengthBound.TOO_LONG, 255, 260), escaped.parts())
        assertSucceeded(phone.syncNow())
        assertEquals(listOf(longest), server.state(ALICE).collections.map { it.name })
        assertConverged(ALICE, phone)
    }

    @Test
    fun `TXT-08 a name that differs only in case or whitespace throws a duplicate name error`() = syncScenario {
        val (phone) = signedIn("phone")
        phone.data.addCollection("Study")
        syncUntilQuiescent(phone)

        val error = assertFailsWith<DuplicateCollectionNameException> { phone.data.addCollection("  STUDY ") }

        assertEquals("Study", error.name)
        assertEquals(listOf("Study"), phone.collectionNames())
        val run = phone.syncNow()
        assertSucceeded(run)
        assertEquals(0, run.posts, "nothing extra pushed")
        assertEquals(listOf("Study"), server.state(ALICE).collections.map { it.name })
    }

    @Test
    fun `TXT-09 non-ASCII case folding matches the server`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        val web = web(ALICE)
        web.createCollection("ÉTUDE")
        web.createCollection("Straße")

        // Written before the web's: when a local create links to a remote collection with the same name, the
        // newer spelling wins, so the phone's must be older for the server to keep "ÉTUDE".
        phone.data.addCollection("étude", at(0))
        phone.data.addCollection("STRASSE", at(0))
        syncUntilQuiescent(phone, tablet)

        // unverified vs Postgres: this assumes production Postgres uses a UTF-8 lc_ctype. The fake
        // models lower() with the root locale, which folds É to é, as a UTF-8 lc_ctype does (a C
        // lc_ctype folds only ASCII), and leaves ß alone, as every lc_ctype does. So étude links to
        // ÉTUDE and STRASSE stays its own collection.
        val names = server.state(ALICE).collections.map { it.name }.sorted()
        assertEquals(listOf("STRASSE", "Straße", "ÉTUDE"), names)
        assertTrue(server.requests.count { it.status == 409 } <= 1, "409 statuses: ${server.requests.count { it.status == 409 }}")
        listOf(phone, tablet).forEach { assertEquals(names, it.collectionNames(), it.name) }
        assertConverged(ALICE, phone, tablet)
    }

    /** TXT-09 the other way: the phone's spelling is newer, so linking keeps it and renames the server's. */
    @Test
    fun `TXT-09 variant, a newer local spelling wins the link`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        web(ALICE).createCollection("ÉTUDE", ClientTimes(T0, T0))

        phone.data.addCollection("étude", at(5_000))
        syncUntilQuiescent(phone, tablet)

        assertEquals(listOf("étude"), server.state(ALICE).collections.map { it.name })
        listOf(phone, tablet).forEach { assertEquals(listOf("étude"), it.collectionNames(), it.name) }
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `TXT-10 Unicode whitespace at the ends of names`() = syncScenario {
        val (phone) = signedIn("phone")
        web(ALICE).createCollection("Study")

        val ideographicSpace = phone.data.addCollection(" Study\u3000")
        val byteOrderMark = assertFailsWith<DuplicateCollectionNameException> { phone.data.addCollection("\uFEFFStudy") }
        syncUntilQuiescent(phone)

        assertEquals("Study", ideographicSpace.name, "trimmed on add")
        assertEquals("Study", byteOrderMark.name, "both names are one collection")
        assertEquals(listOf("Study"), server.state(ALICE).collections.map { it.name })
        assertEquals(listOf("Study"), phone.collectionNames())
        assertConverged(ALICE, phone)
    }

    @Test
    fun `TXT-11 reading bookmark names are trimmed like the server`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")

        phone.data.renameReadingBookmark(ReadingBookmarkSlot.TEAL, "  Juz 30  ", Mushaf.MADANI_1440)
        syncAll(phone, tablet).forEach(::assertSucceeded)
        assertEquals(listOf("Juz 30", "Juz 30", "Juz 30"), slotOneNames(phone, tablet), "server, phone and tablet")

        phone.data.renameReadingBookmark(ReadingBookmarkSlot.TEAL, "   ", Mushaf.MADANI_1440)
        syncAll(phone, tablet).forEach(::assertSucceeded)
        assertEquals(listOf(null, null, null), slotOneNames(phone, tablet), "server, phone and tablet")
    }

    /** Slot 1's name on the server, then on each device. */
    private suspend fun SyncScenario.slotOneNames(vararg devices: SyncDevice): List<String?> =
        listOf(server.state(ALICE).readingBookmarks.singleOrNull { it.slot == 1 }?.name) +
            devices.map { device -> device.data.readingBookmarks(Mushaf.MADANI_1440).first().singleOrNull { it.slot == ReadingBookmarkSlot.TEAL }?.name }

    private fun TextLengthLimitException.parts(): List<Any> = listOf(field, bound, limit, length)
}
