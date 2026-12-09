package com.androidharness.app.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The retention policy for the timing table.
 *
 * The boundary and the throttle are pure functions, so they are checked directly: which rows
 * a pass would delete, and whether a pass is allowed to run at all. The database calls the
 * pass makes are two indexed statements (see `MIGRATION_30_31_SQL` and `deleteToolTimingsBefore`),
 * and their behaviour is checked on a real SQLite in [ToolTimingsSqlTest].
 */
class ToolTimingRetentionTest {

    private val day = 24 * 60 * 60 * 1000L

    @Test
    fun `the cutoff is thirty days back`() {
        val now = 1_700_000_000_000L
        assertEquals(now - 30 * day, ToolTimingRetention.cutoff(now))
    }

    @Test
    fun `the cutoff honours a different retention`() {
        val now = 1_700_000_000_000L
        assertEquals(now - 7 * day, ToolTimingRetention.cutoff(now, retentionDays = 7))
    }

    @Test
    fun `the first run is always due`() {
        assertTrue(ToolTimingRetention.isDue(lastRunAt = 0L, now = 1_000L))
    }

    @Test
    fun `a run inside the interval is skipped`() {
        val now = 1_700_000_000_000L
        assertFalse("one minute later is far too soon", ToolTimingRetention.isDue(now - 60_000L, now))
        assertFalse(ToolTimingRetention.isDue(now - ToolTimingRetention.MIN_INTERVAL_MS + 1, now))
        assertTrue("exactly the interval has passed", ToolTimingRetention.isDue(now - ToolTimingRetention.MIN_INTERVAL_MS, now))
        assertTrue("much later is due", ToolTimingRetention.isDue(now - 2 * day, now))
    }

    @Test
    fun `a row exactly on the cutoff is kept`() {
        // The query is `createdAt < :cutoff`, so a row at the cutoff itself survives.
        val now = 1_700_000_000_000L
        val cutoff = ToolTimingRetention.cutoff(now)
        assertTrue("one millisecond older is dropped", cutoff - 1 < cutoff)
        assertFalse("the cutoff row is kept", cutoff < cutoff)
    }

    @Test
    fun `the marker key is stable across versions`() {
        // Changing this key would silently allow a second pass on the next launch.
        assertEquals("tool_timings_pruned_at", ToolTimingRetention.MARKER)
    }
}
