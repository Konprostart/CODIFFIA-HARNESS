package com.androidharness.app.data.db

import java.sql.Connection
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The statements the retention and stats work depends on, run over real SQLite.
 *
 * The migration is the only place the schema changes, so its statements are executed here
 * exactly as written, then the queries that use the table are checked against the result:
 * which rows a prune removes, and whether the stats query uses its index.
 */
class ToolTimingsSqlTest {

    private val day = 24 * 60 * 60 * 1000L

    private fun open(): Connection =
        DriverManager.getConnection("jdbc:sqlite::memory:").apply { autoCommit = true }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.count(sql: String): Int =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getInt(1) } }

    /** The 29 to 30 table, so a prune can be tested without the whole migration chain. */
    private fun Connection.create30() {
        AppDatabase.MIGRATION_29_30_SQL.forEach { exec(it) }
        // The columns the stats query reads, so its plan can be checked against this schema.
        exec(
            "CREATE TABLE usage_events (rowId INTEGER PRIMARY KEY AUTOINCREMENT, sessionId TEXT NOT NULL, " +
                "providerName TEXT, model TEXT, inputTokens INTEGER NOT NULL DEFAULT 0, " +
                "outputTokens INTEGER NOT NULL DEFAULT 0, createdAt INTEGER NOT NULL)",
        )
    }

    private fun Connection.create31() = AppDatabase.MIGRATION_30_31_SQL.forEach { exec(it) }

    @Test
    fun `31 adds the marker table`() {
        val db = open()
        db.create30()
        db.create31()
        db.exec("INSERT INTO maintenance_markers (key, ranAt) VALUES ('k', 5)")
        assertEquals(5, db.count("SELECT ranAt FROM maintenance_markers WHERE key='k'"))
    }

    @Test
    fun `31 adds the usage index the stats query needs`() {
        val db = open()
        db.create30()
        db.create31()

        val names = mutableSetOf<String>()
        db.createStatement().use { st ->
            st.executeQuery("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='usage_events'").use { rs ->
                while (rs.next()) names += rs.getString(1)
            }
        }
        assertTrue("usage createdAt index missing: $names", "index_usage_events_createdAt" in names)

        val plan = buildString {
            db.createStatement().use { st ->
                st.executeQuery(
                    "EXPLAIN QUERY PLAN SELECT providerName, SUM(inputTokens) FROM usage_events " +
                        "WHERE createdAt >= 1 AND createdAt < 2 GROUP BY sessionId",
                ).use { rs -> while (rs.next()) append(rs.getString("detail")).append(' ') }
            }
        }
        assertTrue("stats should search by index, plan was: $plan", plan.contains("USING INDEX", ignoreCase = true))
        assertTrue("and it should not fall back to a scan: $plan", !plan.contains("SCAN usage_events", ignoreCase = true))
    }

    @Test
    fun `the prune removes only rows older than the cutoff`() {
        val db = open()
        db.create30()
        val now = 1_700_000_000_000L
        val cutoff = ToolTimingRetention.cutoff(now)

        db.exec("INSERT INTO tool_timings VALUES ('old1','s','shell',1,1,'shell',${cutoff - 1})")
        db.exec("INSERT INTO tool_timings VALUES ('old2','s','shell',1,1,'shell',${cutoff - 40 * day})")
        db.exec("INSERT INTO tool_timings VALUES ('edge','s','shell',1,1,'shell',$cutoff)")
        db.exec("INSERT INTO tool_timings VALUES ('new1','s','build',100,1,'build',${cutoff + 1})")
        db.exec("INSERT INTO tool_timings VALUES ('new2','s','build',100,1,'build',$now)")

        db.exec("DELETE FROM tool_timings WHERE createdAt < $cutoff")

        assertEquals("only the two older rows go", 3, db.count("SELECT COUNT(*) FROM tool_timings"))
        assertEquals(1, db.count("SELECT COUNT(*) FROM tool_timings WHERE id='edge'"))
        assertEquals(2, db.count("SELECT COUNT(*) FROM tool_timings WHERE operation='build'"))
    }

    @Test
    fun `the prune on an empty table removes nothing and does not fail`() {
        val db = open()
        db.create30()
        db.exec("DELETE FROM tool_timings WHERE createdAt < 12345")
        assertEquals(0, db.count("SELECT COUNT(*) FROM tool_timings"))
    }

    @Test
    fun `averageOperationMs aggregates only the named kind of work inside the window`() {
        val db = open()
        db.create30()
        db.create31()
        val now = 1_700_000_000_000L
        db.exec("INSERT INTO tool_timings VALUES ('b1','s','shell',1000,1,'build',${now - 10})")
        db.exec("INSERT INTO tool_timings VALUES ('b2','s','shell',3000,1,'build',${now - 20})")
        db.exec("INSERT INTO tool_timings VALUES ('d1','s','shell',99999,1,'download',${now - 30})")
        db.exec("INSERT INTO tool_timings VALUES ('b3','s','shell',7,1,'build',${now - 10 * day})")

        val avg = db.createStatement().use { st ->
            st.executeQuery("SELECT COALESCE(AVG(durationMs), 0) FROM tool_timings WHERE operation = 'build' AND createdAt >= ${now - day}")
                .use { rs -> rs.next(); rs.getLong(1) }
        }
        // The two in-window build rows only: downloads and the old row are excluded.
        assertEquals(2000L, avg)
    }

    @Test
    fun `the operation index is used by the average query`() {
        val db = open()
        db.create30()
        db.create31()
        val plan = buildString {
            db.createStatement().use { st ->
                st.executeQuery("EXPLAIN QUERY PLAN SELECT AVG(durationMs) FROM tool_timings WHERE operation = 'build' AND createdAt >= 0")
                    .use { rs -> while (rs.next()) append(rs.getString("detail")).append(' ') }
            }
        }
        assertTrue("operation average should use an index, plan was: $plan", plan.contains("INDEX", ignoreCase = true))
    }
}
