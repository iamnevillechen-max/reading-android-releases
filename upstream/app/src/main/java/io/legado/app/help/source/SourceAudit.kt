package io.legado.app.help.source

import android.database.sqlite.SQLiteBlobTooBigException
import android.os.SystemClock
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BookSource
import io.legado.app.model.multisource.core.StreamingHash
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import java.io.IOException

/** One checkpoint per completed source, with a reserved share for next-day rechecks. */
internal class SourceAudit(
    private val db: AppDatabase,
    private val store: SourceAuditStore,
    private val endpoint: EndpointCheck,
    private val eligible: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) }
) {
    companion object {
        const val BATCH = 64
        private const val REVIEWS = 12
        internal fun digest(source: BookSource): String = StreamingHash.sha256 { GSON.toJson(source, it) }
    }

    private var nextRequest = 0L
    private val hostReady = hashMapOf<String, Long>()

    private suspend fun ensureIdle() {
        currentCoroutineContext().ensureActive()
        if (!eligible()) throw CancellationException("Reader maintenance paused")
    }

    private suspend fun probe(plan: SourceCheckPlan): Boolean {
        for (url in plan.urls) {
            val ready = maxOf(nextRequest, hostReady[url.host] ?: 0L)
            val wait = ready - SystemClock.elapsedRealtime()
            if (wait > 0) pause(wait)
            ensureIdle()
            val result = try {
                endpoint.check(url)
            } catch (_: IOException) { EndpointResult.UNKNOWN }
            val now = SystemClock.elapsedRealtime()
            nextRequest = now + 1_200L
            hostReady[url.host] = now + 5_000L
            if (result != EndpointResult.MISSING || !plan.canDisable) return false
        }
        return plan.canDisable
    }

    private suspend fun inspect(id: Long, review: Boolean) {
        ensureIdle()
        // An individual rule larger than the device CursorWindow must not block its successors.
        val source = try { BookSourceCleanup.candidate(db, id) } catch (_: SQLiteBlobTooBigException) { null }
        val plan = source?.let(SourceCheckPlan::from)
        val missing = plan != null && probe(plan)
        ensureIdle()
        val now = clock()
        val fingerprint = if (missing && source != null) digest(source) else null
        val hits = if (fingerprint == null) 0 else store.strikes(id, fingerprint, now)
        if (fingerprint != null && hits >= 3) {
            val owner = currentCoroutineContext()
            BookSourceCleanup.disableConfirmed(db, id, fingerprint) { owner.isActive && eligible() }
        }
        ensureIdle()
        store.record(id, now, review, plan != null, fingerprint, hits)
    }

    suspend fun runBatch() {
        ensureIdle()
        val now = clock()
        val after = store.start(now)
        val reviews = store.due(now, REVIEWS)
        val limit = BATCH - reviews.size
        val ids = db.bookSourceDao.auditIds(after, limit)
        for (id in reviews) inspect(id, review = true)
        for (id in ids) {
            ensureIdle()
            if (id in reviews || store.pending(id)) store.advance(id)
            else inspect(id, review = false)
        }
        ensureIdle()
        if (ids.size < limit) store.finished(clock())
    }
}
