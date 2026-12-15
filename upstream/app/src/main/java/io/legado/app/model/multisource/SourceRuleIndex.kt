package io.legado.app.model.multisource

import androidx.sqlite.db.SupportSQLiteDatabase
import io.legado.app.model.multisource.core.CandidateScheduler
import io.legado.app.model.multisource.core.StreamingHash

/** Uses the same read for merge-cache validation and the small reusable source catalogue. */
internal object SourceRuleIndex {
    // Sorting SELECT * by the unindexed customOrder can put all the rule bodies in
    // SQLite's sorter, repeatedly as CursorWindow refills. Sort only row ids globally,
    // then restore the identical order within each small batch. Never change the hash
    // framing: it is also used to protect an existing reader's saved position.
    private const val RULE_BATCH_SIZE = 32
    fun fingerprint(db: SupportSQLiteDatabase, limit: Int, cacheVersion: Int,
        candidates: MutableList<CandidateScheduler.Candidate>? = null): String = StreamingHash.sha256 { writer ->
        StreamingHash.field(writer, "database-config-v2:$cacheVersion:$limit")
        val order = "order by customOrder, bookSourceUrl"
        val slots = List(RULE_BATCH_SIZE) { "?" }.joinToString(",")
        val rules = "select * from book_sources where rowid in ($slots) $order"
        db.query("select rowid from book_sources where enabled = 1 and bookSourceType = 0 $order").use { ids ->
            // Column names are part of the hash even when no sources are enabled.
            db.query("select * from book_sources limit 0").use { cursor ->
                cursor.columnNames.forEach { StreamingHash.field(writer, it) }
            }
            while (ids.moveToNext()) {
                val batch = arrayOfNulls<Any>(RULE_BATCH_SIZE)
                batch[0] = ids.getLong(0)
                for (index in 1 until RULE_BATCH_SIZE) {
                    if (!ids.moveToNext()) break
                    batch[index] = ids.getLong(0)
                }
                db.query(rules, batch).use { cursor ->
                    val sourceUrl = cursor.getColumnIndexOrThrow("bookSourceUrl")
                    val customOrder = cursor.getColumnIndexOrThrow("customOrder")
                    val weight = cursor.getColumnIndexOrThrow("weight")
                    val respondTime = cursor.getColumnIndexOrThrow("respondTime")
                    while (cursor.moveToNext()) {
                        candidates?.add(CandidateScheduler.Candidate(cursor.getString(sourceUrl), false,
                            cursor.getInt(customOrder), when {
                                cursor.getInt(weight) > 0 -> 0
                                cursor.getLong(respondTime) in 1L until 15_000L -> 1
                                else -> 2
                            }))
                        writer.write("row:")
                        for (column in 0 until cursor.columnCount) {
                            StreamingHash.field(writer, if (cursor.isNull(column)) null else cursor.getString(column))
                        }
                    }
                }
            }
        }
    }
}
