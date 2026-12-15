package io.legado.app.help.source

import android.content.Context
import android.os.SystemClock
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.dao.BookSourceDao.CleanupRow
import io.legado.app.data.entities.BookSource
import io.legado.app.service.SourceAuditJobService
import io.legado.app.model.cloud.CloudReader
import splitties.init.appCtx

/**
 * Reversible maintenance. The extra group travels with the flags in the same transaction
 * and backup, so recovery needs no external ledger. Never delete or deserialize a rule.
 */
internal object BookSourceCleanup {
    private const val PAGE = 256
    private const val PREFIX = "自动清理·"
    private const val DISCOVERY = PREFIX + "仅发现"
    private const val SOURCE = PREFIX + "书源"
    private const val BOTH = PREFIX + "书源和发现"
    private val markers = setOf(DISCOVERY, SOURCE, BOTH)
    private val discoveryFailures = setOf("发现失效", "发现目录失效", "发现正文失效")
    private val prefs by lazy { appCtx.getSharedPreferences("source-cleanup", Context.MODE_PRIVATE) }
    private var lastRun: Long? = null
    val enabled get() = prefs.getBoolean("enabled", true)

    data class Counts(val sources: Int = 0, val discovery: Int = 0) {
        val total get() = sources + discovery
    }

    @Synchronized
    fun runAutomatic(afterCheck: Boolean = false) {
        if (!enabled || CloudReader.isEnabled()) return
        val now = SystemClock.elapsedRealtime()
        if (!afterCheck && lastRun?.let { now - it < 30 * 60_000L } == true) return
        try {
            val counts = applyChanges(appDb)
            lastRun = now
            if (counts.total > 0) AppLog.put("自动清理已停用 " + counts.sources + " 个书源、" +
                counts.discovery + " 个发现入口，可在书源管理恢复")
        } catch (error: Exception) {
            AppLog.put("书源自动清理未完成，稍后重试", error)
        }
    }

    /** Called from management on an IO thread. Restoring also pauses future scans. */
    @Synchronized
    fun configure(enable: Boolean, restore: Boolean = false): Counts {
        check(prefs.edit().putBoolean("enabled", enable && !restore).commit())
        SourceAuditJobService.reconcile()
        if (!enabled) runCatching { SourceAuditStore.local.reset() }
        return when {
            restore -> applyChanges(appDb, restore = true)
            enable -> applyChanges(appDb)
            else -> Counts()
        }
    }

    @Synchronized
    fun currentCounts(): Counts = applyChanges(appDb, countOnly = true)

    internal fun candidate(db: AppDatabase, id: Long): BookSource? {
        val source = db.bookSourceDao.auditCandidate(id) ?: return null
        if (source.bookSourceGroup.orEmpty().split(AppPattern.splitGroupRegex).any { it.trim() in markers } ||
            BookSourceRemovalStore.wasRestored(source.bookSourceUrl)) return null
        return source
    }

    /** Revalidate the current rule and references on the writer connection, never over the network. */
    @Synchronized
    internal fun disableConfirmed(db: AppDatabase, id: Long, digest: String, stillIdle: () -> Boolean) {
        if (!enabled || !stillIdle()) return
        db.runInTransaction {
            val source = candidate(db, id) ?: return@runInTransaction
            if (SourceAudit.digest(source) != digest || !stillIdle()) return@runInTransaction
            disable(db, source.bookSourceUrl, source.bookSourceGroup, if (source.enabledExplore) BOTH else SOURCE)
        }
    }

    private fun disable(db: AppDatabase, id: String, groups: String?, tag: String) {
        val tagged = groups?.takeIf { it.isNotBlank() }?.let { "$it,$tag" } ?: tag
        db.bookSourceDao.setCleanupState(id, tagged, tag == DISCOVERY, false)
    }

    private fun marker(row: CleanupRow, groups: List<String>): String? {
        if (groups.any { it in markers } || BookSourceRemovalStore.wasRestored(row.bookSourceUrl)) return null
        val error = row.evidence.orEmpty().substringBefore('\n').removePrefix("// Error: ").trim()
        val checked = row.evidence?.startsWith("// Error: ") == true
        val brokenScript = "js失效" in groups && checked && error.startsWith("SyntaxError:")
        val badAddress = "网站失效" in groups && checked &&
            (error.startsWith("Invalid URL") || error.startsWith("Expected URL scheme"))
        if (row.emptyRule || brokenScript || badAddress) return if (row.enabledExplore) BOTH else SOURCE
        if (checked && row.enabledExplore) {
            val errors = error.split(AppPattern.splitGroupRegex).map { it.trim() }
            if (groups.any { it in discoveryFailures && it in errors }) return DISCOVERY
        }
        return null
    }

    /** Each writer transaction checks the current flags and references before updating. */
    internal fun applyChanges(db: AppDatabase, restore: Boolean = false, countOnly: Boolean = false): Counts {
        var after = ""
        var sources = 0
        var discovery = 0
        val dao = db.bookSourceDao
        do {
            var more = false
            db.runInTransaction {
                val rows = if (restore || countOnly) dao.cleanedPage(after, PREFIX, PAGE)
                    else dao.cleanupPage(after, PAGE)
                more = rows.size == PAGE
                for (row in rows) {
                    after = row.bookSourceUrl
                    val groups = row.bookSourceGroup.orEmpty().split(AppPattern.splitGroupRegex).map { it.trim() }
                    val tag = if (restore || countOnly) groups.singleOrNull { it in markers } ?: continue
                        else marker(row, groups) ?: continue
                    if (restore || countOnly) {
                        // A manual toggle wins over the recorded state.
                        if (row.enabledExplore || row.enabled != (tag == DISCOVERY)) continue
                        if (restore) {
                            val original = row.bookSourceGroup?.removeSuffix(",$tag")?.takeUnless { it == tag }
                            val untagged = if (original != row.bookSourceGroup) original
                                else groups.filter { it.isNotEmpty() && it != tag }.joinToString(",").ifEmpty { null }
                            dao.setCleanupState(after, untagged, true, tag != SOURCE)
                        }
                    } else {
                        disable(db, after, row.bookSourceGroup, tag)
                    }
                    if (tag == DISCOVERY) discovery++ else sources++
                }
            }
        } while (more)
        return Counts(sources, discovery)
    }
}
