package app.tiviate.data.sync

import android.content.SharedPreferences

/** Only timestamps, never credentials. Separate from live-channel lastSyncAt. */
class PortalRefreshSchedule(private val prefs: SharedPreferences? = null) {
    enum class Mode { SKIP, QUICK, FULL }
    data class State(val full: Long = 0, val checked: Long = 0, val attempt: Long = 0)
    private val memory = HashMap<Long, State>()

    @Synchronized fun state(id: Long): State = prefs?.let {
        State(it.getLong("$id.full", 0), it.getLong("$id.checked", 0), it.getLong("$id.attempt", 0))
    } ?: memory[id] ?: State()

    @Synchronized private fun save(id: Long, value: State) {
        memory[id] = value
        prefs?.edit()?.putLong("$id.full", value.full)?.putLong("$id.checked", value.checked)
            ?.putLong("$id.attempt", value.attempt)?.apply()
    }

    @Synchronized fun started(id: Long, now: Long) = save(id, state(id).copy(attempt = now))
    @Synchronized fun succeeded(id: Long, now: Long, full: Boolean) {
        val old = state(id)
        save(id, old.copy(full = if (full) now else old.full, checked = now))
    }
    @Synchronized fun clearAll() {
        memory.clear()
        prefs?.edit()?.clear()?.apply()
    }

    @Synchronized fun clear(id: Long) {
        memory.remove(id)
        prefs?.edit()?.remove("$id.full")?.remove("$id.checked")?.remove("$id.attempt")?.apply()
    }

    fun mode(id: Long, now: Long, manual: Boolean = false, forceFull: Boolean = false, summaryOnly: Boolean = false): Mode =
        decide(state(id), now, manual, forceFull, summaryOnly)

    companion object {
        const val DAY = 86_400_000L
        const val FULL_INTERVAL = 7 * DAY
        const val RETRY_INTERVAL = 6 * 3_600_000L

        fun decide(s: State, now: Long, manual: Boolean = false, forceFull: Boolean = false, summaryOnly: Boolean = false): Mode {
            if (forceFull) return Mode.FULL
            fun fresh(time: Long, age: Long) = time > 0 && now >= time && now - time < age
            if (!manual && fresh(s.attempt, RETRY_INTERVAL)) return Mode.SKIP
            if (summaryOnly) return if (manual || !fresh(s.checked, DAY)) Mode.QUICK else Mode.SKIP
            if (!fresh(s.full, FULL_INTERVAL)) return Mode.FULL
            if (manual || !fresh(s.checked, DAY)) return Mode.QUICK
            return Mode.SKIP
        }
    }
}
