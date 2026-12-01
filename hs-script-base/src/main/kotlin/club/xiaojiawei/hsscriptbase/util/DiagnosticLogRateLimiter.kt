package club.xiaojiawei.hsscriptbase.util

/** Emits the first event and then at most one repeat per interval, reporting suppressed repeats. */
class DiagnosticLogRateLimiter(
    private val intervalMs: Long,
    private val maxKeys: Int = 256,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Decision(val emit: Boolean, val suppressedSinceLastEmission: Int)

    private data class Entry(var lastEmittedAtMs: Long, var suppressed: Int)

    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

    init {
        require(intervalMs > 0) { "intervalMs must be positive" }
        require(maxKeys > 0) { "maxKeys must be positive" }
    }

    @Synchronized
    fun observe(key: String, nowMs: Long = clock()): Decision {
        require(key.isNotBlank()) { "key must not be blank" }
        val entry = entries[key]
        if (entry == null) {
            entries[key] = Entry(nowMs, 0)
            while (entries.size > maxKeys) entries.entries.iterator().run { next(); remove() }
            return Decision(emit = true, suppressedSinceLastEmission = 0)
        }

        if (nowMs >= entry.lastEmittedAtMs && nowMs - entry.lastEmittedAtMs >= intervalMs) {
            val suppressed = entry.suppressed
            entry.lastEmittedAtMs = nowMs
            entry.suppressed = 0
            return Decision(emit = true, suppressedSinceLastEmission = suppressed)
        }
        entry.suppressed++
        return Decision(emit = false, suppressedSinceLastEmission = entry.suppressed)
    }
}
