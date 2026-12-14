package com.quran.shared.pipeline.integration.scenarios

import com.quran.shared.persistence.model.AyahHighlightColor
import com.quran.shared.pipeline.integration.SyncRun
import com.quran.shared.pipeline.integration.assertSucceeded
import com.quran.shared.pipeline.integration.server.ClientTimes
import com.quran.shared.pipeline.integration.server.CollectionRules
import com.quran.shared.pipeline.integration.server.text
import com.quran.shared.pipeline.integration.syncScenario
import com.quran.shared.pipeline.integration.SyncDevice
import com.quran.shared.persistence.util.fromPlatform
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Ayah bookmarks, Favorites and collection memberships. */
class BookmarkScenariosTest {

    /**
     * A verse's bookmark dates come from its memberships, which arrive from the server with client times: a
     * membership's time is its clientUpdatedAt, or its clientCreatedAt, or the server's timestamp. The bookmark was
     * last updated when its earliest surviving saved membership was made, and added with its earliest membership.
     */
    @Test
    fun `bookmark dates of verses from the web follow their memberships`() = syncScenario {
        val (phone) = signedIn("phone")
        val web = web(ALICE)
        val study = web.createCollection("Study")
        val memorize = web.createCollection("Memorize")
        web.addToCollection(study, 2, 255, times = ClientTimes(T0 + 1_000, T0 + 3_000))
        web.addToCollection(memorize, 2, 255, times = ClientTimes(T0 + 2_000, T0 + 2_500))
        assertSucceeded(phone.syncNow())

        assertEquals(T0 + 2_500 to T0 + 2_500, phone.bookmarkDates("Study", 2, 255), "the earliest membership, by clientUpdatedAt")
        assertEquals(T0 + 3_000, phone.addedToCollectionDate("Study", 2, 255), "each membership keeps its own time")
        assertEquals(T0 + 2_500, phone.addedToCollectionDate("Memorize", 2, 255))

        web.removeFromCollection(memorize, 2, 255)
        assertSucceeded(phone.syncNow())
        assertEquals(T0 + 3_000 to T0 + 3_000, phone.bookmarkDates("Study", 2, 255), "the earliest surviving membership")

        server.faults.omitMembershipTimes = setOf("clientUpdatedAt")
        web.addToCollection(study, 3, 18, times = ClientTimes(T0 + 4_000, T0 + 6_000))
        assertSucceeded(phone.syncNow())
        assertEquals(T0 + 4_000 to T0 + 4_000, phone.bookmarkDates("Study", 3, 18), "no clientUpdatedAt: clientCreatedAt")

        server.faults.omitMembershipTimes = setOf("clientUpdatedAt", "clientCreatedAt")
        // Logged times never go back, so the frozen server time is ahead of everything logged so far.
        val serverTime = System.currentTimeMillis() + 3_600_000
        server.clock.frozenAt = serverTime
        web.addToCollection(study, 3, 19, times = ClientTimes(T0 + 5_000, T0 + 5_000))
        assertSucceeded(phone.syncNow())
        // The write logs the bookmark and the membership a millisecond apart (logged times are monotonic).
        val (lastUpdated, added) = phone.bookmarkDates("Study", 3, 19)
        assertEquals(lastUpdated, added)
        assertTrue(lastUpdated in serverTime..serverTime + 5, "no client times: the server's timestamp, $lastUpdated vs $serverTime")
    }

    /** `bookmarkLastUpdated` to `bookmarkAddedDate` of a verse in a collection, in epoch milliseconds. */
    private suspend fun SyncDevice.bookmarkDates(collection: String, sura: Int, ayah: Int): Pair<Long, Long> {
        val bookmark = bookmarkIn(collection, sura, ayah)
        return bookmark.bookmarkLastUpdated.fromPlatform().toEpochMilliseconds() to
            bookmark.bookmarkAddedDate.fromPlatform().toEpochMilliseconds()
    }

    private suspend fun SyncDevice.addedToCollectionDate(collection: String, sura: Int, ayah: Int): Long =
        bookmarkIn(collection, sura, ayah).addedToCollectionDate.fromPlatform().toEpochMilliseconds()

    private suspend fun SyncDevice.bookmarkIn(collection: String, sura: Int, ayah: Int) =
        data.collectionsWithBookmarks.first().single { it.collection.name == collection }
            .bookmarks.single { it.sura == sura && it.ayah == ayah }

    @Test
    fun `BMK-01 add a verse to Favorites`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")

        phone.addToFavorites(2, 255)
        assertSucceeded(phone.syncNow())
        val run = tablet.syncNow()

        assertSucceeded(run)
        val bookmark = assertNotNull(server.state(ALICE).bookmarkAt(2, 255))
        assertTrue(bookmark.inDefault)
        assertTrue(
            run.received.of("COLLECTION_BOOKMARK").any { it.data("collectionId") == "__default__" && it.data("bookmarkId") == bookmark.id },
            "GET carries the __default__ membership"
        )
        assertEquals(listOf("2:255"), tablet.favoriteVerses())
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `BMK-02 remove a verse from Favorites that is in no other collection`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        phone.addToFavorites(2, 255)
        syncUntilQuiescent(phone, tablet)

        phone.removeFromFavorites(2, 255)

        assertSucceeded(phone.syncNow())
        assertSucceeded(tablet.syncNow())
        assertSucceeded(phone.syncNow())
        assertNull(server.state(ALICE).bookmarkAt(2, 255))
        assertEquals(emptyList(), tablet.favoriteVerses())
    }

    @Test
    fun `BMK-04 add a verse to a custom collection`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        val study = phone.data.addCollection("Study")
        syncUntilQuiescent(phone, tablet)

        phone.data.addAyahBookmarkToCollection(study.id, 3, 18)
        assertSucceeded(phone.syncNow())
        assertSucceeded(tablet.syncNow())

        val state = server.state(ALICE)
        assertEquals(setOf("3:18"), state.versesIn(state.collectionNamed("Study")!!.id))
        assertEquals(listOf("3:18"), tablet.versesIn("Study"))
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `BMK-05 remove a verse from a custom collection in one sync attempt`() = syncScenario {
        val (phone) = signedIn("phone")
        phone.data.addAyahBookmarkToCollection(phone.data.addCollection("Study").id, 3, 18)
        syncUntilQuiescent(phone)

        phone.removeFromCollection("Study", 3, 18)
        val run = phone.syncNow()

        assertSucceeded(run)
        assertEquals(1, run.gets, "GETs in the run")
        assertEquals(1, run.posts, "POSTs in the run")

        assertSucceeded(run)
        val state = server.state(ALICE)
        assertEquals(emptySet(), state.versesIn(state.collectionNamed("Study")!!.id))
        assertConverged(ALICE, phone)
    }

    @Test
    fun `BMK-07 replacing with an empty list unbookmarks the verse`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        phone.addToFavorites(2, 255)
        phone.data.setHighlight(2, 255, AyahHighlightColor.BLUE)
        phone.addToFavorites(3, 18)
        syncUntilQuiescent(phone, tablet)

        // Variant 1: the verse is highlighted, so the server keeps the bookmark and clears only the flag.
        phone.data.replaceAyahBookmarkCollections(2, 255, emptyList())
        assertSucceeded(phone.syncNow())
        assertSucceeded(tablet.syncNow())
        assertEquals(setOf("3:18"), server.state(ALICE).favorites)
        listOf(phone, tablet).forEach {
            assertEquals(listOf("3:18"), it.favoriteVerses(), "${it.name} Favorites")
            assertEquals(listOf("2:255 blue"), it.highlightList(), "${it.name} highlights")
        }
        assertConverged(ALICE, phone, tablet)

        // Variant 2: no highlight, so the server deletes the bookmark with its Favorites membership.
        phone.data.replaceAyahBookmarkCollections(3, 18, emptyList())
        assertSucceeded(phone.syncNow())
        assertSucceeded(tablet.syncNow())
        assertNull(server.state(ALICE).bookmarkAt(3, 18))
        assertEquals(emptyList(), tablet.favoriteVerses())
    }

    @Test
    fun `BMK-08 a verse added to a collection created in the same offline session`() = syncScenario {
        val (phone) = signedIn("phone")
        phone.data.addAyahBookmarkToCollection(phone.data.addCollection("New").id, 2, 255)

        val run = phone.syncNow()

        assertSucceeded(run)
        assertTrue(run.postStatuses.all { it == 200 }, "POST statuses ${run.postStatuses}")
        val state = server.state(ALICE)
        assertEquals(setOf("2:255"), state.versesIn(state.collectionNamed("New")!!.id))
        assertConverged(ALICE, phone)
    }

    @Test
    fun `BMK-09 Favorites added before the first login`() = syncScenario {
        val phone = device("phone")
        phone.addToFavorites(2, 255)

        val run = phone.login(ALICE)

        assertSucceeded(run)
        assertEquals(setOf("2:255"), server.state(ALICE).favorites)
        assertTrue(run.accepted.of("COLLECTION_BOOKMARK", "CREATE").any { it.data("collectionId") == "__default__" })
        assertConverged(ALICE, phone)
    }

    @Test
    fun `BMK-10 a web bookmark goes into Favorites`() = syncScenario {
        val (phone) = signedIn("phone")

        web(ALICE).addBookmark(2, 255)
        val run = phone.syncNow()

        assertSucceeded(run)
        assertEquals(0, run.posts)
        assertEquals(listOf("2:255"), phone.favoriteVerses())
        assertConverged(ALICE, phone)
    }

    @Test
    fun `BMK-03 removing from Favorites keeps a verse that is in another collection`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        phone.data.addAyahBookmarkToCollection(phone.data.addCollection("Study").id, 2, 255)
        phone.addToFavorites(2, 255)
        syncUntilQuiescent(phone, tablet)

        phone.removeFromFavorites(2, 255)
        assertSucceeded(phone.syncNow())
        assertSucceeded(tablet.syncNow())

        val bookmark = assertNotNull(server.state(ALICE).bookmarkAt(2, 255), "the server keeps the bookmark")
        assertFalse(bookmark.inDefault, "the Favorites flag is cleared")
        listOf(phone, tablet).forEach {
            assertEquals(emptyList(), it.favoriteVerses(), "${it.name} Favorites")
            assertEquals(listOf("2:255"), it.versesIn("Study"), "${it.name} Study")
        }
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `BMK-06 replaceAyahBookmarkCollections sets the membership set exactly`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        val a = phone.data.addCollection("A")
        val b = phone.data.addCollection("B")
        phone.data.addAyahBookmarkToCollection(a.id, 2, 255)
        phone.addToFavorites(2, 255)
        phone.data.setHighlight(2, 255, AyahHighlightColor.BLUE)
        syncUntilQuiescent(phone, tablet)

        phone.data.replaceAyahBookmarkCollections(2, 255, listOf(a.id, b.id))
        assertSucceeded(phone.syncNow())
        assertSucceeded(tablet.syncNow())

        val state = server.state(ALICE)
        assertEquals(setOf("2:255"), state.versesIn(state.collectionNamed("A")!!.id))
        assertEquals(setOf("2:255"), state.versesIn(state.collectionNamed("B")!!.id))
        assertEquals(emptySet(), state.favorites)
        listOf(phone, tablet).forEach {
            assertEquals(listOf("2:255"), it.versesIn("A"), "${it.name} A")
            assertEquals(listOf("2:255"), it.versesIn("B"), "${it.name} B")
            assertEquals(emptyList(), it.favoriteVerses(), "${it.name} Favorites")
            assertEquals(listOf("2:255 blue"), it.highlightList(), "${it.name} highlights")
        }
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `BMK-11 a web removal from Favorites deletes the bookmark`() = syncScenario {
        val (phone) = signedIn("phone")
        phone.addToFavorites(2, 255)
        syncUntilQuiescent(phone)

        web(ALICE).removeFromFavorites(2, 255)

        // The remote BOOKMARK and membership DELETEs only remove the verse locally; nothing is pushed back.
        val runs = listOf(phone.syncNow(), phone.syncNow())
        runs.forEach(::assertSucceeded)
        assertNull(server.state(ALICE).bookmarkAt(2, 255))
        assertEquals(emptyList(), phone.favoriteVerses())
        assertEquals(0, runs.sumOf { it.posts }, "no DELETE echo")
        assertConverged(ALICE, phone)
    }

    @Test
    fun `BMK-12 a web collection delete cascades to the device`() = syncScenario {
        val (phone) = signedIn("phone")
        val study = phone.data.addCollection("Study")
        phone.data.addAyahBookmarkToCollection(study.id, 2, 255)
        phone.data.addAyahBookmarkToCollection(study.id, 3, 18)
        phone.addToFavorites(3, 18)
        syncUntilQuiescent(phone)
        val web = web(ALICE)

        web.deleteCollection(web.collectionId("Study")!!)
        val run = phone.syncNow()

        assertSucceeded(run)
        assertEquals(0, run.posts)
        assertEquals(emptyList(), phone.collectionNames())
        assertEquals(listOf("3:18"), phone.favoriteVerses())
        assertTrue(phone.data.collectionsWithBookmarks.first().none { c -> c.bookmarks.any { it.sura == 2 && it.ayah == 255 } }, "2:255 is bookmarked nowhere")
        assertConverged(ALICE, phone)
    }

    @Test
    fun `BMK-13 a server bookmark with no membership is not shown`() = syncScenario {
        val (phone) = signedIn("phone")

        web(ALICE).setAyahReadingBookmark(1, 5, 3)
        val runs = listOf(phone.syncNow(), phone.syncNow())

        runs.forEach(::assertSucceeded)
        val legacy = assertNotNull(server.state(ALICE).bookmarkAt(5, 3), "slot 1 made a legacy bookmark")
        assertFalse(legacy.inDefault)
        assertTrue(phone.data.collectionsWithBookmarks.first().all { it.bookmarks.isEmpty() }, "5:3 is in no collection")
        assertEquals(0, runs.sumOf { it.posts }, "nothing pushed")
        assertConverged(ALICE, phone)
    }

    @Test
    fun `BMK-14 the same verse added to Favorites on two devices`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        phone.addToFavorites(2, 255)
        tablet.addToFavorites(2, 255)

        assertSucceeded(phone.syncNow())
        assertSucceeded(tablet.syncNow())
        syncUntilQuiescent(phone, tablet)

        assertEquals(1, server.state(ALICE).bookmarks.count { it.key == 2 && it.verse == 255 })
        listOf(phone, tablet).forEach { assertEquals(listOf("2:255"), it.favoriteVerses(), "${it.name} Favorites") }
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `BMK-15 concurrent membership changes in one collection`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        phone.data.addAyahBookmarkToCollection(phone.data.addCollection("Study").id, 2, 255)
        syncUntilQuiescent(phone, tablet)

        phone.removeFromCollection("Study", 2, 255)
        tablet.data.addAyahBookmarkToCollection(tablet.collectionId("Study"), 3, 18)
        repeat(2) { syncAll(phone, tablet).forEach(::assertSucceeded) }

        val state = server.state(ALICE)
        assertEquals(setOf("3:18"), state.versesIn(state.collectionNamed("Study")!!.id))
        listOf(phone, tablet).forEach { assertEquals(listOf("3:18"), it.versesIn("Study"), it.name) }
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `BMK-16 adding to a collection the web deleted`() = syncScenario {
        val (phone) = signedIn("phone")
        phone.data.addCollection("Study")
        syncUntilQuiescent(phone)
        val web = web(ALICE)

        web.deleteCollection(web.collectionId("Study")!!)
        phone.data.addAyahBookmarkToCollection(phone.collectionId("Study"), 2, 255)

        // Edit beats delete: the added verse recreates the collection.
        assertSucceeded(phone.syncNow())
        syncUntilQuiescent(phone)
        assertEquals(listOf("2:255"), phone.versesIn("Study"), "the edit beats the delete")
        val state = server.state(ALICE)
        assertEquals(setOf("2:255"), state.versesIn(assertNotNull(state.collectionNamed("Study")).id))
        assertConverged(ALICE, phone)
    }

    @Test
    fun `BMK-17 a bookmark delete split from its membership delete across GET pages`() = syncScenario {
        val (phone) = signedIn("phone")
        phone.addToFavorites(2, 255)
        syncUntilQuiescent(phone)
        // More than 1000 rows, not a page cap. 999 changes come first, so the BOOKMARK DELETE ends
        // page 1 and its Favorites membership DELETE starts page 2.
        val web = web(ALICE)
        repeat(999) {
            val verse = "2:${it % 286 + 1}"
            web.createNote("Seeded note number $it", "$verse-$verse", times = ClientTimes(createdAt = T0 + it))
        }

        web.removeFromFavorites(2, 255)

        val run = phone.syncNow()

        assertEquals(listOf("BOOKMARK DELETE", "COLLECTION_BOOKMARK DELETE"), run.firstPageBoundary(), "the deletes straddle pages 1 and 2")
        assertSucceeded(run)
        assertEquals(0, run.posts, "no DELETE echo")
        assertEquals(emptyList(), phone.favoriteVerses())
        assertConverged(ALICE, phone)
    }

    @Test
    fun `BMK-18 page and surah bookmarks from the web are left alone`() = syncScenario {
        val (phone) = signedIn("phone")
        val web = web(ALICE)
        val page = web.addPageBookmark(300)
        val surah = web.addSurahBookmark(18)

        assertSucceeded(phone.syncNow())
        assertEquals(EMPTY_SNAPSHOT, phone.snapshot(), "the phone shows neither")
        phone.addToFavorites(2, 255)
        phone.data.addAyahBookmarkToCollection(phone.data.addCollection("Study").id, 3, 18)
        syncUntilQuiescent(phone)

        val state = server.state(ALICE)
        assertEquals(listOf(page, surah), state.bookmarks.filter { it.type != "ayah" }.map { it.id })
        assertTrue(state.bookmarks.filter { it.type != "ayah" }.all { it.inDefault }, "still in Favorites on the server")
        val ids = setOf(page, surah, CollectionRules.defaultId(page), CollectionRules.defaultId(surah))
        val touched = server.posts("phone").flatMap { it.mutations }.filter { it.data("bookmarkId") in ids || it.text("resourceId") in ids }
        assertEquals(emptyList(), touched, "the phone never pushed a change to them")
        assertConverged(ALICE, phone)
    }

    @Test
    fun `BMK-19 ayah bookmarks are mushaf-agnostic`() = syncScenario {
        val (phone) = signedIn("phone")
        web(ALICE).addBookmark(2, 255, mushafId = INDOPAK_16_LINE)

        assertSucceeded(phone.syncNow())
        assertEquals(listOf("2:255"), phone.favoriteVerses(), "the phone shows the IndoPak bookmark")
        phone.removeFromFavorites(2, 255)

        assertSucceeded(phone.syncNow())
        assertEquals(emptyList(), server.state(ALICE).bookmarks, "the removal deleted the same bookmark, with no second one")
        assertConverged(ALICE, phone)
    }

    /** Favorites from before quran.com-users-backend#1491 have no `__default__` log; GET has only their BOOKMARK. */
    @Test
    fun `BMK-20 legacy Favorites with no membership log arrive on the first sync`() = syncScenario {
        val web = web(ALICE)
        val study = web.createCollection("Study")
        server.faults.legacyFavorites = true
        web.addBookmark(1, 2)
        web.addBookmark(3, 1)
        web.addToCollection(study, 2, 255)
        web.setAyahReadingBookmark(1, 5, 3)
        server.faults.legacyFavorites = false
        web.addBookmark(4, 1)

        val phone = device("phone")
        val run = phone.login(ALICE)

        assertSucceeded(run)
        assertEquals(listOf("1:2", "3:1", "4:1"), phone.favoriteVerses(), "not the Study verse nor the reading bookmark")
        assertEquals(listOf("2:255"), phone.versesIn("Study"))
        assertEquals(0, run.posts)
        assertConverged(ALICE, phone)
    }

    @Test
    fun `BMK-21 a legacy favorite leaves Favorites when its flag clears or its bookmark goes`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        val web = web(ALICE)
        server.faults.legacyFavorites = true
        listOf(2, 3, 4).forEach { web.addBookmark(1, it) }
        web.addToCollection(web.createCollection("Study"), 1, 2)
        syncUntilQuiescent(phone, tablet)
        assertEquals(listOf("1:2", "1:3", "1:4"), phone.favoriteVerses())

        // Still with no membership log: 1:2 stays bookmarked in Study with its flag cleared, and 1:3's bookmark goes.
        web.removeFromFavorites(1, 2)
        web.removeFromFavorites(1, 3)
        val runs = syncAll(phone, tablet)
        runs.forEach(::assertSucceeded)
        assertEquals(0, runs.sumOf { it.posts })
        listOf(phone, tablet).forEach { assertEquals(listOf("1:4"), it.favoriteVerses(), "${it.name} Favorites") }
        assertEquals(listOf("1:2"), phone.versesIn("Study"))

        server.faults.legacyFavorites = false
        tablet.removeFromFavorites(1, 4)
        syncUntilQuiescent(tablet, phone)
        assertEquals(emptySet(), server.state(ALICE).favorites)
        assertEquals(emptyList(), phone.favoriteVerses())
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `BMK-22 a bookmark-only update leaves logged memberships alone`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        val web = web(ALICE)
        web.addBookmark(2, 255, times = ClientTimes(T0 + 1_000, T0 + 2_000))
        web.addToCollection(web.createCollection("Study"), 4, 1)
        web.addToFavorites(4, 1)
        web.removeFromFavorites(4, 1)
        syncUntilQuiescent(phone, tablet)
        val dates = phone.bookmarkDates("Favorites", 2, 255)

        // Slot 1 moves onto the favorite, then off it onto 4:1, which left Favorites earlier.
        val runs = listOf(2 to 255, 4 to 1).flatMap { (sura, ayah) -> web.setAyahReadingBookmark(1, sura, ayah); syncAll(phone, tablet) }

        runs.forEach(::assertSucceeded)
        assertTrue(runs.flatMap { it.received }.of("BOOKMARK").isNotEmpty())
        assertEquals(emptyList(), runs.flatMap { it.received }.of("COLLECTION_BOOKMARK"), "bookmark-only updates")
        assertEquals(0, runs.sumOf { it.posts })
        listOf(phone, tablet).forEach {
            assertEquals(listOf("2:255"), it.favoriteVerses(), "${it.name} Favorites")
            assertEquals(listOf("4:1"), it.versesIn("Study"), "${it.name} Study")
        }
        assertEquals(dates, phone.bookmarkDates("Favorites", 2, 255))
        assertConverged(ALICE, phone, tablet)
    }

    @Test
    fun `BMK-23 emptying a collection keeps it and syncs like removing each verse`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        val (laptop) = signedIn("laptop", account = BOB)
        listOf(phone, laptop).forEach { device ->
            val study = device.data.addCollection("Study")
            listOf(2 to 255, 3 to 18).forEach { (sura, ayah) -> device.data.addAyahBookmarkToCollection(study.id, sura, ayah) }
            device.data.addAyahBookmarkToCollection(device.data.addCollection("Review").id, 2, 255)
            device.addToFavorites(3, 18)
            device.data.setHighlight(2, 255, AyahHighlightColor.BLUE)
        }
        syncUntilQuiescent(phone, tablet)
        syncUntilQuiescent(laptop)
        // Added offline just before Delete All, so the server never hears of it.
        listOf(phone, laptop).forEach { it.data.addAyahBookmarkToCollection(it.collectionId("Study"), 5, 5) }

        assertEquals(3, phone.data.removeAllAyahBookmarksFromCollection(phone.collectionId("Study")))
        listOf(2 to 255, 3 to 18, 5 to 5).forEach { (sura, ayah) -> assertTrue(laptop.removeFromCollection("Study", sura, ayah)) }
        val run = phone.syncNow()
        val singles = laptop.syncNow()
        assertSucceeded(run)
        assertSucceeded(singles)
        assertSucceeded(tablet.syncNow())

        assertEquals(List(2) { "COLLECTION_BOOKMARK DELETE" }, run.accepted.map { "${it.resource} ${it.type}" })
        assertEquals(
            emptyList(),
            server.posts("phone").flatMap { it.mutations }.filter { it.data("key") == "5" && it.data("verseNumber") == "5" },
            "no CREATE or DELETE of 5:5"
        )
        assertEquals(singles.acceptedByCollectionName(server.state(BOB)), run.acceptedByCollectionName(server.state(ALICE)), "the pushes")
        assertEquals(server.state(BOB).ayahDataByName, server.state(ALICE).ayahDataByName, "the server's data")
        val state = server.state(ALICE)
        assertNull(state.bookmarkAt(5, 5))
        assertEquals(emptySet(), state.versesIn(assertNotNull(state.collectionNamed("Study"), "Study stays").id))
        assertEquals(setOf("2:255"), state.versesIn(state.collectionNamed("Review")!!.id))
        assertEquals(setOf("3:18"), state.favorites)
        listOf(phone, tablet).forEach {
            assertEquals(emptyList(), it.versesIn("Study"), "${it.name} Study")
            assertEquals(listOf("2:255"), it.versesIn("Review"), "${it.name} Review")
            assertEquals(listOf("3:18"), it.favoriteVerses(), "${it.name} Favorites")
            assertEquals(listOf("2:255 blue"), it.highlightList(), "${it.name} highlights")
        }
        assertConverged(ALICE, phone, tablet)
        assertConverged(BOB, laptop)

        assertEquals(0, phone.data.removeAllAyahBookmarksFromCollection(phone.collectionId("Study")), "Study is empty")
        assertEquals(0, phone.syncNow().also(::assertSucceeded).posts, "nothing to push")
    }

    @Test
    fun `BMK-24 emptying Favorites syncs like removing each favorite`() = syncScenario {
        val (phone, tablet) = signedIn("phone", "tablet")
        val (laptop) = signedIn("laptop", account = BOB)
        // A legacy favorite: the server never logged its __default__ membership, only the bookmark's flag.
        server.faults.legacyFavorites = true
        listOf(ALICE, BOB).forEach { web(it).addBookmark(1, 2) }
        server.faults.legacyFavorites = false
        listOf(phone, laptop).forEach { device ->
            listOf(2 to 255, 3 to 18, 4 to 1).forEach { (sura, ayah) -> device.addToFavorites(sura, ayah) }
            device.data.addAyahBookmarkToCollection(device.data.addCollection("Study").id, 3, 18)
            device.data.setHighlight(4, 1, AyahHighlightColor.GREEN)
        }
        syncUntilQuiescent(phone, tablet)
        syncUntilQuiescent(laptop)

        assertEquals(listOf("1:2", "2:255", "3:18", "4:1"), phone.favoriteVerses())

        assertEquals(4, phone.data.removeAllAyahBookmarksFromCollection(phone.favoritesId()))
        listOf(1 to 2, 2 to 255, 3 to 18, 4 to 1).forEach { (sura, ayah) -> assertTrue(laptop.removeFromFavorites(sura, ayah)) }
        val run = phone.syncNow()
        val singles = laptop.syncNow()
        assertSucceeded(run)
        assertSucceeded(singles)
        syncUntilQuiescent(phone, tablet)
        syncUntilQuiescent(laptop)

        assertEquals(List(4) { "COLLECTION_BOOKMARK DELETE" }, run.accepted.map { "${it.resource} ${it.type}" })
        assertEquals(singles.acceptedByCollectionName(server.state(BOB)), run.acceptedByCollectionName(server.state(ALICE)), "the pushes")
        assertEquals(server.state(BOB).ayahDataByName, server.state(ALICE).ayahDataByName, "the server's data")
        val state = server.state(ALICE)
        assertEquals(emptySet(), state.favorites)
        assertNull(state.bookmarkAt(2, 255), "a verse in no other collection loses its bookmark")
        assertNull(state.bookmarkAt(1, 2), "the legacy favorite's bookmark goes too")
        assertEquals(setOf("3:18"), state.versesIn(state.collectionNamed("Study")!!.id))
        listOf(phone, tablet).forEach {
            assertEquals(emptyList(), it.favoriteVerses(), "${it.name} Favorites stays, empty")
            assertEquals(listOf("3:18"), it.versesIn("Study"), "${it.name} Study")
            assertEquals(listOf("4:1 green"), it.highlightList(), "${it.name} highlights")
        }
        assertConverged(ALICE, phone, tablet)
        assertConverged(BOB, laptop)
    }

    /** The last entry of the run's first GET page and the first entry of its second. */
    private fun SyncRun.firstPageBoundary(): List<String> {
        val (first, second) = requests.filter { it.method == "GET" && it.status == 200 }.take(2).map { page ->
            (Json.parseToJsonElement(page.response!!).jsonObject["data"]!!.jsonObject["mutations"] as JsonArray).map { it as JsonObject }
        }
        return listOf(first.last(), second.first()).map { "${it.resource} ${it.type}" }
    }

    private companion object {
        /** The 16-line IndoPak mushaf, whose pages are the `pages_548` group. */
        const val INDOPAK_16_LINE = 7
    }
}
