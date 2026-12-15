package io.legado.app.multisource

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.model.ReadBook
import io.legado.app.model.multisource.MultiSourceManager
import io.legado.app.service.BaseReadAloudService
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

@RunWith(AndroidJUnit4::class)
class ChapterPrefetchFailureTest {
    // Also runs on 1.2.12. Call its real suspend function under the test's exception
    // boundary rather than letting an uncaught IO error kill the instrumentation process.
    @Test fun unreadableFutureChapterIsACacheMiss() = runBlocking {
        withFixture { book, chapter, path ->
            preloadIndex(chapter.index)
            joinDownloads()
            assertNull(BookHelp.getContent(book, chapter, allowMultiSource = false))
            assertFalse(BookHelp.hasContent(book, chapter))
            assertTrue(path.isDirectory)
            assertEquals(0, ReadBook.durChapterIndex)
            assertEquals(17, ReadBook.durChapterPos)
        }
    }

    @Test fun preloaderContinuesAndRetriesAfterCacheRecovery() = runBlocking {
        withFixture { book, chapter, path ->
            val oldDownloaded = ReadBook.downloadedChapters.toSet()
            val oldFailures = ReadBook.downloadFailChapters.toMap()
            val oldTask = ReadBook.preDownloadTask
            val oldCount = AppConfig.preDownloadNum
            try {
                ReadBook.downloadedChapters.clear()
                ReadBook.downloadFailChapters.clear()
                AppConfig.preDownloadNum = 3
                preloadRange()
                assertTrue(3 in ReadBook.downloadedChapters)
                assertFalse(2 in ReadBook.downloadedChapters)
                check(path.delete())
                BookHelp.saveText(book, chapter, "修复后的第二章本地原文。")
                preloadRange()
                assertTrue(2 in ReadBook.downloadedChapters)
                assertEquals("修复后的第二章本地原文。", BookHelp.getContent(book, chapter, false))
                assertEquals(17, ReadBook.durChapterPos)
            } finally {
                ReadBook.preDownloadTask?.takeIf { it !== oldTask }?.cancel()
                ReadBook.preDownloadTask = oldTask
                ReadBook.downloadedChapters.clear()
                ReadBook.downloadedChapters.addAll(oldDownloaded)
                ReadBook.downloadFailChapters.clear()
                ReadBook.downloadFailChapters.putAll(oldFailures)
                AppConfig.preDownloadNum = oldCount
            }
        }
    }

    private suspend fun preloadRange() {
        ReadBook::class.java.getDeclaredMethod("preDownload").apply { isAccessible = true }.invoke(ReadBook)
        ReadBook.executor.submit { }.get(5, TimeUnit.SECONDS)
        val task = checkNotNull(ReadBook.preDownloadTask)
        withTimeout(10_000) { task.join() }
        assertFalse(task.isCancelled)
        joinDownloads()
    }

    private suspend fun preloadIndex(index: Int): Unit = suspendCoroutineUninterceptedOrReturn { continuation ->
        try {
            ReadBook::class.java.getDeclaredMethod("downloadIndex", Int::class.javaPrimitiveType, Continuation::class.java)
                .apply { isAccessible = true }.invoke(ReadBook, index, continuation)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    private suspend fun joinDownloads() = withTimeout(5_000) {
        checkNotNull(ReadBook.downloadScope.coroutineContext[Job]).children.toList().joinAll()
    }

    private suspend fun withFixture(checkResult: suspend (Book, BookChapter, File) -> Unit) {
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && ReadBook.book == null &&
            ReadBook.callBack == null && !BaseReadAloudService.isRun && ReadBook.preDownloadTask?.isActive != true)
        val token = System.nanoTime()
        val origin = "https://prefetch-$token.invalid"
        val book = Book(bookUrl = "$origin/book", origin = origin, name = "离线预读$token",
            totalChapterNum = 4, canUpdate = false)
        val chapters = List(4) { BookChapter(url = "$origin/$it", title = "测试章节$it",
            bookUrl = book.bookUrl, index = it) }
        val folder = File(BookHelp.cachePath, book.getFolderName())
        val path = File(folder, chapters[2].getFileName())
        check(!folder.exists() && appDb.bookDao.getBook(book.bookUrl) == null)
        val oldEnabled = MultiSourceManager.enabled
        val oldSource = ReadBook.bookSource
        val oldSize = ReadBook.chapterSize
        val oldIndex = ReadBook.durChapterIndex
        val oldPosition = ReadBook.durChapterPos
        try {
            // No original source or alternate lookup is available to make network requests.
            MultiSourceManager.enabled = false
            appDb.bookDao.insert(book)
            appDb.bookChapterDao.insert(*chapters.toTypedArray())
            ReadBook.book = book
            ReadBook.bookSource = null
            ReadBook.chapterSize = chapters.size
            ReadBook.durChapterIndex = 0
            ReadBook.durChapterPos = 17
            check(path.mkdirs()) // exists() succeeds, but readText() cannot read a directory.
            BookHelp.saveText(book, chapters[3], "后续章节本地原文。")
            checkResult(book, chapters[2], path)
        } finally {
            ReadBook.book = null
            ReadBook.bookSource = oldSource
            ReadBook.chapterSize = oldSize
            ReadBook.durChapterIndex = oldIndex
            ReadBook.durChapterPos = oldPosition
            MultiSourceManager.enabled = oldEnabled
            appDb.bookDao.delete(book)
            folder.deleteRecursively()
        }
    }
}
