package io.legado.app.help.source

import kotlinx.coroutines.Job
import java.util.WeakHashMap

/** All reader windows and both speech/audio service lifetimes have priority, even on lock. */
internal object SourceAuditGate {
    private val owners = WeakHashMap<Any, Unit>()
    private var active: Job? = null

    @Synchronized fun enter(owner: Any) {
        owners[owner] = Unit
        active?.cancel()
    }

    @Synchronized fun leave(owner: Any) {
        owners.remove(owner)
    }

    @Synchronized fun claim(job: Job): Boolean {
        if (owners.isNotEmpty() || active?.isCompleted == false) return false
        active = job
        return true
    }

    @Synchronized fun release(job: Job) {
        if (active === job) active = null
    }

    @Synchronized fun stop() {
        active?.cancel()
    }
}
