package io.legado.app.multisource

import android.content.Context
import android.os.Build
import io.legado.app.data.appDb
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.help.source.BookSourceCleanup
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BookSourceCleanupTest {
    private fun owned(block: (AppDatabase) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try { block(db) } finally { db.close() }
    }

    private fun rule(name: String) = BookSource(bookSourceUrl = "https://owned.invalid/$name",
        bookSourceName = name, bookSourceGroup = "收藏；发现失效", bookSourceComment = "// Error: 发现失效\n\n备注",
        searchUrl = "/search", exploreUrl = "测试::/list")

    @Test fun automaticPassWorksByDefaultAndRestoreSurvivesANewCheck() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName == "io.multiread.reader.debug" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val prefs = context.getSharedPreferences("source-cleanup", Context.MODE_PRIVATE)
        val dao = appDb.bookSourceDao
        check(!prefs.contains("enabled") && dao.allCount() == 0 && appDb.bookDao.allBookCount == 0)
        val item = rule("check")
        try {
            dao.insert(item)
            assertTrue(BookSourceCleanup.enabled)
            BookSourceCleanup.runAutomatic()
            assertEquals(1, BookSourceCleanup.currentCounts().discovery)
            assertEquals(1, BookSourceCleanup.configure(enable = false, restore = true).discovery)
            BookSourceCleanup.runAutomatic(afterCheck = true)
            assertFalse(BookSourceCleanup.enabled)
            assertEquals(0, BookSourceCleanup.currentCounts().total)
            assertTrue(dao.getBookSource(item.bookSourceUrl)!!.enabledExplore)
            assertEquals(1, BookSourceCleanup.configure(enable = true).discovery)
        } finally {
            dao.delete(item.bookSourceUrl)
            check(prefs.edit().remove("enabled").commit())
        }
    }

    @Test fun reversibleAcrossMultiplePagesWithNoRuleOrOrderLoss() = owned { db ->
        val dao = db.bookSourceDao
        val empty = BookSource(bookSourceUrl = "https://empty.invalid/", enabledExplore = false)
        val broken = rule("script").copy(bookSourceGroup = "js失效", bookSourceComment = "// Error: SyntaxError: bad rule")
        db.runInTransaction {
            dao.insert(empty, broken)
            repeat(660) { dao.insertNewLocalSource(rule("$it").copy(customOrder = it)) }
        }
        val expected = BookSourceCleanup.Counts(2, 660)
        assertEquals(expected, BookSourceCleanup.applyChanges(db))
        assertEquals(0, BookSourceCleanup.applyChanges(db).total)
        assertEquals(expected, BookSourceCleanup.applyChanges(db, countOnly = true))
        assertEquals(662, dao.allCount())
        assertEquals(660, dao.allEnabledPart.size)
        assertTrue(dao.aggregateExploreParts.isEmpty())
        assertFalse(dao.getBookSource(broken.bookSourceUrl)!!.enabled)
        assertEquals(expected, BookSourceCleanup.applyChanges(db, restore = true))
        assertEquals(0, BookSourceCleanup.applyChanges(db, countOnly = true).total)
        assertFalse(dao.getBookSource(empty.bookSourceUrl)!!.enabledExplore)
        assertTrue(dao.getBookSource(broken.bookSourceUrl)!!.enabledExplore)
        repeat(660) {
            val actual = dao.getBookSource(rule("$it").bookSourceUrl)!!
            assertTrue(actual.enabled && actual.enabledExplore)
            assertEquals(rule("$it").bookSourceGroup, actual.bookSourceGroup)
            assertEquals("// Error: 发现失效\n\n备注", actual.bookSourceComment)
            assertEquals("测试::/list", actual.exploreUrl)
            assertEquals("/search", actual.searchUrl)
            assertEquals(it, actual.customOrder)
        }
    }

    @Test fun protectsShelfCredentialsTemporaryFailuresAndManualChoices() = owned { db ->
        val dao = db.bookSourceDao
        val shelf = rule("shelf")
        val keep = listOf(shelf, rule("login").copy(loginUrl = "/login"), rule("loginUi").copy(loginUi = "form"),
            rule("header").copy(header = "owned"), rule("auth").copy(loginCheckJs = "test"),
            rule("timeout").copy(bookSourceGroup = "网站失效", bookSourceComment = "// Error: timeout"),
            rule("dns").copy(bookSourceGroup = "网站失效", bookSourceComment = "// Error: Unable to resolve host"),
            rule("similar").copy(bookSourceGroup = "不是发现失效"), rule("noProof").copy(bookSourceComment = ""),
            rule("import").copy(bookSourceGroup = null, searchUrl = null, exploreUrl = null, bookUrlPattern = "url"),
            rule("manual").copy(enabled = false), rule("cloud").copy(searchUrl = "reader-cloud://source"))
        dao.insert(*keep.toTypedArray())
        db.bookDao.insertRaw(Book(bookUrl = "https://owned.invalid/story", origin = shelf.bookSourceUrl))
        assertEquals(0, BookSourceCleanup.applyChanges(db).total)
        val user = rule("user")
        dao.insert(user)
        assertEquals(1, BookSourceCleanup.applyChanges(db).discovery)
        dao.enableExplore(user.bookSourceUrl, true)
        assertEquals(0, BookSourceCleanup.applyChanges(db).total)
        assertTrue(dao.getBookSource(user.bookSourceUrl)!!.enabledExplore)
        assertEquals(0, BookSourceCleanup.applyChanges(db, restore = true).total)
        keep.forEach {
            val actual = dao.getBookSource(it.bookSourceUrl)!!
            assertEquals(it.enabled, actual.enabled)
            assertEquals(it.enabledExplore, actual.enabledExplore)
            assertEquals(it.bookSourceGroup, actual.bookSourceGroup)
        }
    }
}
