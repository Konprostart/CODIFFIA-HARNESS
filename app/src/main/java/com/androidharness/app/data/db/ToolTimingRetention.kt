package com.androidharness.app.data.db

/**
 * Keeps the timing table from growing forever.
 *
 * Every tool call writes a row, so an active session adds hundreds a day. The table is only
 * useful for the last few weeks, so rows older than [retentionDays] are dropped. The policy is
 * kept out of the database layer so it can be tested without a device.
 */
internal object ToolTimingRetention {

    /** How long a timing is kept. A month is enough to read recent speed. */
    const val RETENTION_DAYS = 30

    /** Do not run more often than this, however many times the app is opened. */
    const val MIN_INTERVAL_MS = 6 * 60 * 60 * 1000L

    /** Rows recorded before this instant are dropped. */
    fun cutoff(now: Long, retentionDays: Int = RETENTION_DAYS): Long =
        now - retentionDays.toLong() * 24 * 60 * 60 * 1000L

    /** True when a run now is allowed, given the last run's time (0 when it never ran). */
    fun isDue(lastRunAt: Long, now: Long, intervalMs: Long = MIN_INTERVAL_MS): Boolean =
        lastRunAt <= 0L || now - lastRunAt >= intervalMs

    /**
     * Runs one retention pass and records when it ran.
     *
     * Returns the number of rows dropped, or null when the pass was skipped or failed. A
     * failure is swallowed on purpose: pruning timings must never stop the app from starting,
     * and the next pass tries again.
     */
    suspend fun run(dao: HarnessDao, lastRunAt: Long, now: Long = System.currentTimeMillis()): Int? {
        if (!isDue(lastRunAt, now)) return null
        return runCatching {
            val removed = dao.deleteToolTimingsBefore(cutoff(now))
            dao.recordMaintenance(MaintenanceMarkerEntity(MARKER, now))
            removed
        }.getOrNull()
    }

    /** Marker key, so the interval survives restarts without a new preference. */
    const val MARKER = "tool_timings_pruned_at"
}
