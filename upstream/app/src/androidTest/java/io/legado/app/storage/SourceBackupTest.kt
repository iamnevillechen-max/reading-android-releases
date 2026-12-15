package io.legado.app.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.gson.stream.JsonReader
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.RssSource
import io.legado.app.help.storage.SourceBackup
import io.legado.app.utils.GSON
import io.legado.app.utils.writeToOutputStream
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SourceBackupTest {
    private fun isolated(block: suspend (AppDatabase, File) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "backup-test-${UUID.randomUUID()}"
        val directory = File(context.cacheDir, name).apply { check(mkdirs()) }
        val database = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        try {
            runBlocking { block(database, directory) }
        } finally {
            database.close()
            context.deleteDatabase(name)
            directory.deleteRecursively()
        }
    }

    @Test fun oldJsonFormatIncludesDisabledAndTiedRowsInTheirOriginalOrder() = isolated { db, dir ->
        SourceBackup.write(db, dir)
        assertTrue(dir.listFiles()!!.isEmpty())
        // URL order differs from both insertion and custom order.
        for (i in 38 downTo 0) {
            db.bookSourceDao.insert(BookSource(bookSourceUrl = "https://book.invalid/$i",
                enabled = i % 2 == 0, customOrder = i % 3, bookSourceName = "合成书源 $i",
                searchUrl = "/search?q={{key}}&page={{page}}"))
            db.rssSourceDao.insert(RssSource(sourceUrl = "https://rss.invalid/$i",
                customOrder = i % 4, enabled = i % 2 == 1, ruleTitle = "标题 $i"))
        }
        SourceBackup.write(db, dir)
        fun reference(rows: List<*>): ByteArray = ByteArrayOutputStream().also {
            GSON.writeToOutputStream(it, rows)
        }.toByteArray()
        assertArrayEquals(reference(db.bookSourceDao.all), File(dir, "bookSource.json").readBytes())
        assertArrayEquals(reference(db.rssSourceDao.all), File(dir, "rssSources.json").readBytes())
    }

    @Test(timeout = 180_000) fun fullSizeSyntheticRulesRoundTripWithoutBuildingTheWholeList() = isolated { db, dir ->
        val menu = "分类::/" + "m".repeat(3_300)
        val longMenu = "尾类::/" + "z".repeat(308_070)
        val script = "/*" + "x".repeat(1_600) + "*/"
        db.runInTransaction {
            (0 until 20_706).chunked(64).forEach { batch ->
                db.bookSourceDao.insertCloudNew(*batch.map { index ->
                    BookSource(bookSourceUrl = "https://book.invalid/$index", customOrder = index,
                        enabled = index % 3 != 0, jsLib = script,
                        exploreUrl = when {
                            index == 20_705 -> longMenu
                            index < 10_381 -> menu
                            else -> null
                        })
                }.toTypedArray())
            }
            db.rssSourceDao.insertCloudNew(*(0 until 443).map { index ->
                RssSource(sourceUrl = "https://rss.invalid/$index", customOrder = index, ruleTitle = "title-$index")
            }.toTypedArray())
        }
        SourceBackup.write(db, dir)
        val books = File(dir, "bookSource.json")
        assertTrue(books.length() > 66_000_000)
        JsonReader(books.bufferedReader()).use { reader ->
            reader.beginArray()
            repeat(20_706) { index ->
                val source = GSON.fromJson<BookSource>(reader, BookSource::class.java)
                assertEquals("https://book.invalid/$index", source.bookSourceUrl)
                assertEquals(index % 3 != 0, source.enabled)
                assertEquals(script, source.jsLib)
                if (index == 20_705) assertEquals(longMenu, source.exploreUrl)
                if (index < 10_381) assertEquals(menu, source.exploreUrl)
            }
            reader.endArray()
        }
        JsonReader(File(dir, "rssSources.json").bufferedReader()).use { reader ->
            reader.beginArray()
            repeat(443) { index ->
                val source = GSON.fromJson<RssSource>(reader, RssSource::class.java)
                assertEquals("title-$index", source.ruleTitle)
            }
            reader.endArray()
        }
    }

    @Test fun cancellationOrConcurrentDeletionCannotPublishPartialData() = isolated { _, dir ->
        val file = File(dir, "bookSource.json").apply { writeText("previous") }
        val ids = (0..80).map { "https://book.invalid/$it" }
        var queries = 0
        try {
            SourceBackup.writeFile(file, ids, BookSource::bookSourceUrl) { batch ->
                assertTrue(batch.size <= 16)
                queries++
                batch.dropLast(if (queries == 2) 1 else 0).map { BookSource(bookSourceUrl = it) }
            }
            fail("An incomplete list must not replace an earlier backup")
        } catch (_: IOException) {
            assertEquals(2, queries)
        }
        coroutineScope {
            val child = launch {
                val job = coroutineContext.job
                SourceBackup.writeFile(file, ids, BookSource::bookSourceUrl) { batch ->
                    queries++
                    job.cancel()
                    batch.map { BookSource(bookSourceUrl = it) }
                }
            }
            child.join()
            assertTrue(child.isCancelled)
        }
        assertEquals(3, queries)
        assertEquals("previous", file.readText())
        assertEquals(listOf(file), dir.listFiles()!!.toList())
    }
}
