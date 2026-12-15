package io.legado.app.aggregation

import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.model.aggregation.ExploreAggregation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Same public entry point on old and new APKs. No source/network access or real rules. */
@RunWith(AndroidJUnit4::class)
class DiscoveryMenuPressureTest {
    private fun retainedBytes(): Long {
        val runtime = Runtime.getRuntime()
        repeat(2) { runtime.gc(); runtime.runFinalization() }
        return runtime.totalMemory() - runtime.freeMemory()
    }

    @Test(timeout = 180_000)
    fun firstRoundDoesNotPinThirtyThousandMenus() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName == "io.multiread.reader.debug" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val dao = appDb.bookSourceDao
        check(dao.allCount() == 0 && appDb.bookDao.allBookCount == 0)
        val size = 30_000
        val base = "https://owned-pressure.invalid/"
        val padding = "x".repeat(1240)
        try {
            appDb.runInTransaction {
                repeat(size) { i ->
                    dao.insertNewLocalSource(BookSource(bookSourceUrl = base + i, customOrder = i,
                        bookSourceName = "Owned $i", searchUrl = "/search",
                        exploreUrl = "目录$i::/books/$padding/$i"))
                }
            }
            val before = retainedBytes()
            val first = runBlocking { ExploreAggregation.routes(context, refresh = true) }
            val growth = (retainedBytes() - before) / 1024
            val message = "30000 menus, retained growth = $growth KiB, first round = " + first.size
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("stream", "$message\n") })
            assertEquals(size, ExploreAggregation.catalogueProgress.totalSources)
            assertTrue(message, first.size in 1..128)
            assertTrue(message, first.all { it.url.endsWith("/" + it.source.customOrder) })
            // The input contains >35 MiB even in a one-byte string representation.
            assertTrue(message, growth < 32 * 1024)
        } finally {
            appDb.runInTransaction {
                appDb.openHelper.writableDatabase.execSQL(
                    "delete from book_sources where bookSourceUrl like ?", arrayOf(base + "%"))
            }
        }
    }
}
