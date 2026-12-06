package com.quran.shared.persistence.repository

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.quran.shared.persistence.MobileSyncDatabase
import com.quran.shared.persistence.TestDatabaseDriver
import com.quran.shared.persistence.at
import com.quran.shared.persistence.input.ImportNote
import com.quran.shared.persistence.input.PersistenceImportData
import com.quran.shared.persistence.repository.importdata.PersistenceImportRepositoryImpl
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class ImportScaleTest {
    @Test
    fun `importing notes with the same creation time does not rescan the note table per note`() = runBlocking {
        val driver = NoteReadCounter(TestDatabaseDriver().createDriver())
        try {
            val database = MobileSyncDatabase(driver)
            val repository = PersistenceImportRepositoryImpl(database.quran, database.synced)
            val notes = (0 until 20_000).map { ImportNote("Imported note $it", 2, 1 + it % 286, 2, 1 + it % 286, at(100), at(100)) }

            repository.importData(PersistenceImportData(notes = notes.take(1)))
            val singleNoteReads = driver.noteReads
            repository.importData(PersistenceImportData(notes = notes.drop(1)))

            assertEquals(singleNoteReads, driver.noteReads - singleNoteReads, "note table reads per import")
            val created = database.synced.notesQueries.createdAts().executeAsList().sorted()
            assertEquals((100L until 100L + notes.size).toList(), created)
        } finally {
            driver.close()
        }
    }

    private class NoteReadCounter(private val delegate: SqlDriver) : SqlDriver by delegate {
        private val fromNote = Regex("""\bFROM\s+note\b""", RegexOption.IGNORE_CASE)
        var noteReads = 0
            private set

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?
        ): QueryResult<R> {
            if (fromNote.containsMatchIn(sql)) noteReads++
            return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
        }
    }
}
