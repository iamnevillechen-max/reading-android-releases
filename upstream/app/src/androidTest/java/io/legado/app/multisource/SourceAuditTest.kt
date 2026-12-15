package io.legado.app.multisource

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Cache
import io.legado.app.help.source.BookSourceCleanup
import io.legado.app.help.source.EndpointCheck
import io.legado.app.help.source.EndpointResult
import io.legado.app.help.source.SourceAudit
import io.legado.app.help.source.SourceAuditStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID

/** Inert URLs, virtual clock, isolated Room and the real on-disk resume format. */
@RunWith(AndroidJUnit4::class)
class SourceAuditTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var store: SourceAuditStore
    private var now = 1_800_000_000_000L
    private val requests = mutableListOf<String>()
    private var idle = true
    private var answer = EndpointCheck { EndpointResult.MISSING }
    private val dao get() = db.bookSourceDao

    private fun rule(index: Int) = BookSource(bookSourceUrl = "https://feed$index.example.org",
        bookSourceName = "Owned $index", bookSourceGroup = "原始分组", customOrder = index,
        searchUrl = "/search?q={{key}}&page={{page}}", exploreUrl = "分类::/list")
    private fun fixture(block: suspend (File) -> Unit) {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val folder = File(context.cacheDir, "audit-" + UUID.randomUUID()).apply { check(mkdirs()) }
        val path = File(folder, "state.db")
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        store = SourceAuditStore(path)
        try { runBlocking { block(path) } }
        finally { store.close(); db.close(); folder.deleteRecursively() }
    }

    private suspend fun batch() {
        SourceAudit(db, store, EndpointCheck { url ->
            requests.add(url.toString())
            answer.check(url)
        }, eligible = { idle }, clock = { now }, pause = {}).runBatch()
    }

    @Test fun threeIndependentDaysAreRequiredAndRestorationPreservesOriginalFlags() = fixture { path ->
        val a = rule(1)
        val b = rule(2).copy(enabledExplore = false)
        dao.insert(a, b)
        batch()
        assertEquals(5, requests.size)
        assertEquals(2, store.status().pending)
        store.close()
        store = SourceAuditStore(path)
        now += SourceAuditStore.DAY - 1
        batch()
        assertEquals(5, requests.size)
        now++
        batch()
        assertEquals(10, requests.size)
        assertTrue(dao.getBookSource(a.bookSourceUrl)!!.enabled)
        now += SourceAuditStore.DAY
        batch()
        assertEquals(15, requests.size)
        assertEquals(0, store.status().pending)
        assertEquals(0, dao.allEnabledPart.size)
        assertEquals(2, dao.allCount())
        assertEquals(2, BookSourceCleanup.applyChanges(db, restore = true).sources)
        for (original in listOf(a, b)) {
            val restored = dao.getBookSource(original.bookSourceUrl)!!
            assertTrue(restored.enabled)
            assertEquals(original.enabledExplore, restored.enabledExplore)
            assertEquals(original.bookSourceGroup, restored.bookSourceGroup)
            assertEquals(original.exploreUrl, restored.exploreUrl)
            assertEquals(original.searchUrl, restored.searchUrl)
        }
    }

    @Test fun skipPrivateReferencedAndDisabledRulesBeforeAnyTraffic() = fixture {
        val shelf = rule(1)
        dao.insert(shelf, rule(2).copy(loginUrl = "/login"), rule(3).copy(header = "credentials"),
            rule(4).copy(loginUi = "form"), rule(5).copy(enabled = false), rule(6).copy(jsLib = "throw 1"),
            rule(7).copy(loginCheckJs = "true"), rule(8).copy(bookSourceType = 2), rule(9),
            rule(10), rule(11).copy(searchUrl = "reader-cloud://source"),
            rule(12).copy(bookSourceGroup = "自动清理·书源和发现"))
        db.bookDao.insertRaw(Book(bookUrl = "owned", origin = shelf.bookSourceUrl))
        db.cacheDao.insert(Cache("loginHeader_" + rule(9).bookSourceUrl, "owned"),
            Cache("userInfo_" + rule(10).bookSourceUrl, "owned"))
        batch()
        assertTrue(requests.isEmpty())
        assertEquals(12, store.status().visited)
        assertEquals(0, store.status().checked)
    }

    @Test fun editingReenablingOrAddingToShelfWhileCheckingCannotDisableANewRule() = fixture {
        val a = rule(1)
        val b = rule(2)
        val c = rule(3)
        dao.insert(a, b, c)
        batch()
        now += SourceAuditStore.DAY
        batch()
        now += SourceAuditStore.DAY
        answer = EndpointCheck { url ->
            if (url.encodedPath == "/") when (url.host) {
                "feed1.example.org" -> dao.insert(a.copy(searchUrl = "/changed"))
                "feed2.example.org" -> db.bookDao.insertRaw(Book(bookUrl = "owned", origin = b.bookSourceUrl))
                "feed3.example.org" -> db.cacheDao.insert(Cache("userInfo_" + c.bookSourceUrl, "owned"))
            }
            EndpointResult.MISSING
        }
        batch()
        assertEquals(3, dao.allEnabledPart.size)
        assertEquals("/changed", dao.getBookSource(a.bookSourceUrl)!!.searchUrl)
        assertEquals(0, store.status().pending)
    }

    @Test fun oneSuccessErrorOrChangedFingerprintBreaksTheEvidenceChain() = fixture {
        val rows = (1..5).map { if (it == 4) rule(it).copy(exploreUrl = "一::/gone&&二::/list") else rule(it) }
        dao.insert(*rows.toTypedArray())
        batch()
        assertEquals(5, store.status().pending)
        now += SourceAuditStore.DAY
        dao.update(rows.last().copy(searchUrl = "/new"))
        answer = EndpointCheck { url ->
            when {
                url.host == "feed1.example.org" -> EndpointResult.REACHABLE
                url.host == "feed2.example.org" && url.encodedPath == "/" -> EndpointResult.UNKNOWN
                url.host == "feed3.example.org" -> throw IOException("offline")
                url.host == "feed4.example.org" && url.encodedPath == "/list" -> EndpointResult.REACHABLE
                else -> EndpointResult.MISSING
            }
        }
        batch()
        assertEquals(1, store.status().pending)
        now += SourceAuditStore.DAY
        batch()
        assertEquals(5, dao.allEnabledPart.size)
        assertEquals(1, store.status().pending)
    }

    @Test fun lossOfChargingOrWifiCannotCountTheInterruptedRequest() = fixture { path ->
        dao.insert(rule(1), rule(2), rule(3))
        answer = EndpointCheck {
            if (it.host == "feed2.example.org") idle = false
            EndpointResult.REACHABLE
        }
        try { batch(); fail("expected cancellation") } catch (_: CancellationException) { }
        assertEquals(1, store.status().visited)
        assertEquals(1, store.status().checked)
        store.close()
        store = SourceAuditStore(path)
        answer = EndpointCheck { EndpointResult.REACHABLE }
        idle = true
        batch()
        assertEquals(3, store.status().checked)
        assertEquals(4, requests.size)
        assertEquals(requests[1], requests[2])
        assertEquals(0, store.status().pending)
        batch()
        assertEquals(4, requests.size)
        dao.insert(rule(4))
        batch()
        assertEquals(5, requests.size)
        now += SourceAuditStore.INTERVAL
        batch()
        assertEquals(9, requests.size)
    }

    @Test(timeout = 120_000) fun thirtyThousandRowsUseOneSmallWindowAndKeepProgressAfterRestart() = fixture { path ->
        db.runInTransaction {
            for (index in 1..30_000) dao.insertNewLocalSource(rule(index))
        }
        answer = EndpointCheck { EndpointResult.REACHABLE }
        batch()
        assertEquals(64, requests.size)
        assertEquals(64, store.status().visited)
        store.close()
        store = SourceAuditStore(path)
        batch()
        assertEquals(128, requests.distinct().size)
        assertEquals(128, store.status().visited)
        assertTrue(requests[64].contains("feed65.example.org"))
        assertEquals(30_000, dao.allCount())
    }
}
