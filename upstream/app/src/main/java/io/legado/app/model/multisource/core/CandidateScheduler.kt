package io.legado.app.model.multisource.core

/** Per-book discovery progress: failures may defer a source, but never pin discovery to a prefix. */
object CandidateScheduler {
    const val MAX_HISTORY = 128
    const val RETRY_DELAY = 60_000L
    private const val VERIFIED_CACHE_AGE = 24 * 60 * 60 * 1000L

    data class Candidate(val id: String, val known: Boolean, val order: Int, val priority: Int = 0,
        val knownAt: Long = 0) {
        fun knownPosition() = KnownPosition(knownAt, order, id)
    }
    data class KnownPosition(val time: Long, val order: Int, val id: String) : Comparable<KnownPosition> {
        override fun compareTo(other: KnownPosition) = compareValuesBy(this, other,
            { it.time }, { it.order }, { it.id })
    }
    data class Health(val retryUntil: Long = 0, val successful: Boolean = false, val knownAt: Long = 0)
    data class State(val cursor: String? = null, val history: Map<String, Health> = emptyMap(),
        val knownThrough: KnownPosition? = null)
    data class Selection(val candidates: List<Candidate>, val state: State)
    enum class Outcome { SUCCESS, NO_MATCH, TIMEOUT, FAILURE }

    private val standardOrder = compareBy<Candidate> { it.order }.thenBy { it.id }
    private val rescueOrder = compareBy<Candidate> { it.priority }.then(standardOrder)
    private val discoveryOrder = compareBy<Candidate> { it.knownAt }.then(standardOrder)

    /** Immutable, shared by preloads and foreground reads of the same source revision. */
    class Catalogue(candidates: List<Candidate>) {
        private val byId = candidates.associateBy { it.id }
        private val ordinary = candidates.sortedWith(standardOrder)
        private val prioritized by lazy { ordinary.sortedWith(rescueOrder) }

        /** Only the history, current book matches and the requested slice need inspection. */
        fun choose(state: State, now: Long, limit: Int, known: Map<String, Long>,
            excluded: Set<String>, rescue: Boolean): Selection {
            val ordered = if (rescue) prioritized else ordinary
            val comparator = if (rescue) rescueOrder else standardOrder
            val count = limit.coerceIn(1, 6)
            fun metadata(candidate: Candidate): Candidate {
                val time = known[candidate.id] ?: return candidate
                return candidate.copy(known = true, knownAt = time)
            }
            fun freshKnown(candidate: Candidate): Boolean {
                if (!candidate.known || state.knownThrough?.let { candidate.knownPosition() <= it } == true) return false
                val health = state.history[candidate.id]
                return health == null || candidate.knownAt > health.knownAt
            }
            fun available(candidate: Candidate) =
                (state.history[candidate.id]?.retryUntil ?: 0) <= now || freshKnown(candidate)

            val selected = state.history.asSequence()
                .filter { (id, health) -> health.successful && id !in excluded }
                .mapNotNull { byId[it.key] }.map(::metadata).filter(::available)
                .sortedWith(comparator).take(count).toMutableList()
            // Fresh manual matches can override backoff once. Keep at most six, even if
            // a manual search found the same book in thousands of sources.
            val remaining = count - selected.size
            val fresh = ArrayList<Candidate>(remaining)
            if (remaining > 0) for (id in known.keys) {
                if (id in excluded || state.history[id]?.successful == true) continue
                val candidate = metadata(byId[id] ?: continue)
                if (!freshKnown(candidate)) continue
                val position = fresh.indexOfFirst { discoveryOrder.compare(candidate, it) < 0 }
                if (position >= 0) fresh.add(position, candidate)
                else if (fresh.size < remaining) fresh.add(candidate)
                if (fresh.size > remaining) fresh.removeAt(remaining)
            }
            selected += fresh
            val knownThrough = fresh.lastOrNull()?.knownPosition() ?: state.knownThrough
            var cursor = fresh.lastOrNull()?.id ?: state.cursor
            // An excluded cursor was absent from the old filtered list. Start at the
            // beginning in that case, including subsequent waves within one chapter.
            val previous = cursor?.takeUnless { it in excluded }?.let { byId[it] }
            val cursorIndex = previous?.let { ordered.binarySearch(it, comparator) } ?: -1
            for (step in 1..ordered.size) {
                if (selected.size == count) break
                val source = ordered[(cursorIndex + step) % ordered.size]
                if (source.id in excluded || selected.any { it.id == source.id }) continue
                val candidate = metadata(source)
                if (!available(candidate)) continue
                selected += candidate
                cursor = candidate.id
            }
            return Selection(selected, state.copy(cursor = cursor, knownThrough = knownThrough))
        }
    }

    fun choose(candidates: List<Candidate>, state: State, now: Long, limit: Int): Selection =
        Catalogue(candidates).choose(state, now, limit,
            candidates.asSequence().filter { it.known }.associate { it.id to it.knownAt },
            emptySet(), rescue = true)

    fun record(state: State, sourceId: String, outcome: Outcome, now: Long, knownAt: Long = 0): State {
        val history = LinkedHashMap(state.history)
        val previous = history.remove(sourceId)
        val attemptedKnownAt = maxOf(knownAt, previous?.knownAt ?: 0)
        history[sourceId] = if (outcome == Outcome.SUCCESS) Health(successful = true, knownAt = attemptedKnownAt)
            else Health(retryUntil = now + RETRY_DELAY, knownAt = attemptedKnownAt)
        while (history.size > MAX_HISTORY) history.remove(history.keys.first())
        // The cursor is independent of the bounded history: evicting old failures must not
        // restart at source one when a library contains thousands of sources.
        return state.copy(history = history)
    }

    /** A cached miss is reusable briefly, rather than preventing further discovery for a day. */
    fun cacheReusable(created: Long, now: Long, corroborated: Boolean): Boolean {
        val age = now - created
        val maximumAge = if (corroborated) VERIFIED_CACHE_AGE else RETRY_DELAY
        return age >= 0 && age < maximumAge
    }
}
