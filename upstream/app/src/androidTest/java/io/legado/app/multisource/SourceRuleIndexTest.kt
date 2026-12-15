package io.legado.app.multisource

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BookSource
import io.legado.app.model.multisource.SourceRuleIndex
import io.legado.app.model.multisource.core.CandidateScheduler
import io.legado.app.model.multisource.core.StreamingHash
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SourceRuleIndexTest {
    @Test(timeout = 60_000) fun batchedRulesKeepTheExistingCacheHashAndRescueOrder() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val room = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val db = room.openHelper.readableDatabase
            assertEquals(previousHash(db), SourceRuleIndex.fingerprint(db, 3, 3))
            // Insertion order, URL order and custom order all differ. Large rows cross
            // a CursorWindow and the final batch contains fewer than 32 entries.
            val menu = "自写分类::/owned/".repeat(10_000)
            val fixture = (1..137).reversed().map { number ->
                BookSource(bookSourceUrl = "https://source.invalid/$number", bookSourceName = "测试 $number",
                    bookSourceType = if (number == 3) 1 else 0, enabled = number != 4,
                    customOrder = number % 11, weight = if (number == 17) 1 else 0,
                    respondTime = if (number == 109) 14_999 else 15_000,
                    exploreUrl = if (number % 7 == 0) menu else null)
            }
            room.bookSourceDao.insert(*fixture.toTypedArray())
            val indexed = mutableListOf<CandidateScheduler.Candidate>()
            val digest = SourceRuleIndex.fingerprint(db, 3, 3, indexed)
            assertEquals(previousHash(db), digest)
            val expected = fixture.filter { it.enabled && it.bookSourceType == 0 }
                .sortedWith(compareBy<BookSource> { it.customOrder }.thenBy { it.bookSourceUrl })
            assertEquals(expected.map { it.bookSourceUrl }, indexed.map { it.id })
            val catalogue = CandidateScheduler.Catalogue(indexed)
            val selected = catalogue.choose(CandidateScheduler.State(), 0, 2, emptyMap(), emptySet(), rescue = true)
            assertEquals(listOf("https://source.invalid/17", "https://source.invalid/109"),
                selected.candidates.map { it.id })
            val last = expected.last()
            room.bookSourceDao.update(last.copy(bookSourceName = last.bookSourceName.replace("测试", "修正")))
            val updated = SourceRuleIndex.fingerprint(db, 3, 3)
            assertNotEquals(digest, updated)
            assertEquals(previousHash(db), updated)
        } finally {
            room.close()
        }
    }

    private fun previousHash(db: SupportSQLiteDatabase) = StreamingHash.sha256 { writer ->
        StreamingHash.field(writer, "database-config-v2:3:3")
        db.query("select * from book_sources where enabled = 1 and bookSourceType = 0 " +
            "order by customOrder, bookSourceUrl").use { cursor ->
            cursor.columnNames.forEach { StreamingHash.field(writer, it) }
            while (cursor.moveToNext()) {
                writer.write("row:")
                for (column in 0 until cursor.columnCount) {
                    StreamingHash.field(writer, if (cursor.isNull(column)) null else cursor.getString(column))
                }
            }
        }
    }
}
