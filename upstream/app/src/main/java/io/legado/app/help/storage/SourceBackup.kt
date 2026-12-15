package io.legado.app.help.storage

import com.google.gson.stream.JsonWriter
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.RssSource
import io.legado.app.utils.GSON
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException

/** Keep only ordered IDs and one small batch of full rules during a local or WebDAV backup. */
internal object SourceBackup {
    private const val BATCH_SIZE = 16

    suspend fun write(db: AppDatabase, directory: File) {
        currentCoroutineContext().ensureActive()
        writeFile(File(directory, "bookSource.json"), db.bookSourceDao.backupSourceIds(),
            BookSource::bookSourceUrl, db.bookSourceDao::backupSources)
        currentCoroutineContext().ensureActive()
        writeFile(File(directory, "rssSources.json"), db.rssSourceDao.backupSourceIds(),
            RssSource::sourceUrl) { db.rssSourceDao.getRssSources(*it.toTypedArray()) }
    }

    internal suspend fun <T : Any> writeFile(
        file: File,
        ids: List<String>,
        idOf: (T) -> String,
        load: (List<String>) -> List<T>
    ) {
        val context = currentCoroutineContext()
        context.ensureActive()
        // Empty collections were always omitted from the ZIP.
        if (ids.isEmpty()) return
        val directory = requireNotNull(file.parentFile)
        directory.mkdirs()
        val pending = File.createTempFile(file.name, ".part", directory)
        try {
            JsonWriter(pending.bufferedWriter()).use { writer ->
                writer.setIndent("  ")
                writer.beginArray()
                for (start in ids.indices step BATCH_SIZE) {
                    context.ensureActive()
                    val batch = ids.subList(start, minOf(start + BATCH_SIZE, ids.size))
                    val sources = load(batch).associateBy(idOf)
                    // SQL IN has no guaranteed order. Abort if a source vanished mid-backup.
                    for (id in batch) {
                        context.ensureActive()
                        val row = sources[id] ?: throw IOException("备份期间来源已变更，请重试")
                        GSON.toJson(row, row.javaClass, writer)
                    }
                }
                writer.endArray()
            }
            context.ensureActive()
            if (!pending.renameTo(file)) throw IOException("保存来源备份失败")
        } finally {
            pending.delete()
        }
    }
}
