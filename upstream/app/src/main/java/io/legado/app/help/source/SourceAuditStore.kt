package io.legado.app.help.source

import android.database.sqlite.SQLiteDatabase
import splitties.init.appCtx
import java.io.Closeable
import java.io.File

/** Local disposable checkpoints. No URLs, titles, credentials, responses or rule bodies. */
internal class SourceAuditStore(file: File) : Closeable {
    companion object {
        val local by lazy { SourceAuditStore(File(appCtx.noBackupFilesDir, "source-audit-v1.db")) }
        const val DAY = 86_400_000L
        const val INTERVAL = 7 * DAY
    }

    private val db = SQLiteDatabase.openOrCreateDatabase(file, null).apply {
        execSQL("create table if not exists progress (id integer primary key, cursor_id integer, " +
            "restart_at integer, visited integer, checked integer, last_check integer)")
        execSQL("insert or ignore into progress values (1,0,0,0,0,0)")
        execSQL("create table if not exists missing (id integer primary key, digest text, hits integer, seen integer)")
        execSQL("create index if not exists review_date on missing(seen)")
    }

    data class Status(val cursor: Long, val restart: Long, val visited: Int, val checked: Int,
        val lastCheck: Long, val pending: Int)

    fun status(): Status = db.rawQuery("select cursor_id,restart_at,visited,checked,last_check," +
        "(select count(*) from missing) from progress where id=1", null).use {
        check(it.moveToFirst())
        Status(it.getLong(0), it.getLong(1), it.getInt(2), it.getInt(3), it.getLong(4), it.getInt(5))
    }

    fun start(now: Long): Long {
        val state = status()
        if (state.restart == 0L || state.restart in (now + 1)..(now + INTERVAL)) return state.cursor
        db.execSQL("update progress set cursor_id=0,restart_at=0,visited=0,checked=0")
        return 0
    }

    fun finished(now: Long) {
        // New imports with larger ids can join the queue before the next full pass.
        db.execSQL("update progress set restart_at=? where restart_at=0 and visited>0", arrayOf(now + INTERVAL))
    }

    fun due(now: Long, limit: Int): List<Long> = db.rawQuery(
        "select id from missing where seen <= ? order by seen,id limit ?",
        arrayOf((now - DAY).toString(), limit.toString())
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }

    fun pending(id: Long): Boolean = db.rawQuery(
        "select 1 from missing where id=?", arrayOf(id.toString())
    ).use { it.moveToFirst() }

    fun advance(id: Long) {
        db.execSQL("update progress set cursor_id=?,restart_at=0,visited=visited+1", arrayOf(id))
    }

    // Only consecutive observations of exactly the same rule, at least one day apart.
    fun strikes(id: Long, digest: String, now: Long): Int =
        db.rawQuery("select hits,seen from missing where id=? and digest=?", arrayOf(id.toString(), digest)).use {
            if (!it.moveToFirst()) return 1
            val age = now - it.getLong(1)
            when {
                age !in 0..(30 * DAY) -> 1
                age < DAY -> 0 // Too early, keep the previous timestamp.
                else -> it.getInt(0) + 1
            }
        }

    fun record(id: Long, now: Long, review: Boolean, contacted: Boolean, digest: String?, hits: Int) {
        db.beginTransaction()
        try {
            if (digest == null || hits >= 3) {
                db.execSQL("delete from missing where id=?", arrayOf(id))
            } else if (hits > 0) {
                db.execSQL("insert or replace into missing values (?,?,?,?)", arrayOf<Any>(id, digest, hits, now))
            }
            if (!review) {
                db.execSQL("update progress set cursor_id=?,restart_at=0,visited=visited+1,checked=checked+?",
                    arrayOf(id, if (contacted) 1 else 0))
            }
            if (contacted) db.execSQL("update progress set last_check=?", arrayOf(now))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun reset() {
        db.execSQL("delete from missing")
        db.execSQL("update progress set cursor_id=0,restart_at=0,visited=0,checked=0,last_check=0")
    }

    override fun close() = db.close()
}
