package com.androidharness.app.data.db

import java.sql.Connection
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 29 to 30 upgrade, run over a real SQLite file with real rows in it.
 *
 * This project sets `exportSchema = false`, so Room's `MigrationTestHelper` has no schema to
 * compare against, and the app has no Android test layer that could run one on a device. The
 * statements are therefore taken from the migration itself — [AppDatabase.MIGRATION_29_30_SQL]
 * is the same list the migration executes — and driven over a real database file here, then
 * the rows are read back. The point is that the user's data is still there, not that the SQL
 * parsed.
 */
class Migration29To30Test {

    private fun open(): Connection =
        DriverManager.getConnection("jdbc:sqlite::memory:").apply { autoCommit = true }

    private fun Connection.exec(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.count(table: String): Int =
        createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> rs.next(); rs.getInt(1) }
        }

    private fun Connection.firstString(sql: String): String? =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null } }

    private fun Connection.version(): Int =
        createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { rs -> rs.next(); rs.getInt(1) } }

    private fun Connection.setVersion(v: Int) = exec("PRAGMA user_version=$v")

    /** One of everything a user would have on 29: a chat, its messages, a project, a memory. */
    private fun Connection.seedVersion29() {
        exec("CREATE TABLE sessions (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, updatedAt INTEGER NOT NULL)")
        exec("CREATE TABLE messages (id TEXT NOT NULL PRIMARY KEY, sessionId TEXT NOT NULL, role TEXT NOT NULL, text TEXT NOT NULL)")
        exec("CREATE TABLE projects (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, kind TEXT NOT NULL)")
        exec("CREATE TABLE memories (id TEXT NOT NULL PRIMARY KEY, text TEXT NOT NULL, scope TEXT NOT NULL)")
        exec("CREATE TABLE usage_events (rowId INTEGER PRIMARY KEY AUTOINCREMENT, sessionId TEXT NOT NULL, inputTokens INTEGER NOT NULL)")
        exec("CREATE TABLE session_file_changes (id TEXT NOT NULL PRIMARY KEY, sessionId TEXT NOT NULL, relPath TEXT NOT NULL)")

        exec("INSERT INTO sessions VALUES ('s1', 'Kept chat', 200)")
        exec("INSERT INTO messages VALUES ('m1', 's1', 'USER', 'hello')")
        exec("INSERT INTO messages VALUES ('m2', 's1', 'ASSISTANT', 'hi there')")
        exec("INSERT INTO projects VALUES ('p1', 'Kept project', 'APP')")
        exec("INSERT INTO memories VALUES ('mem1', 'A fact', 'GLOBAL')")
        exec("INSERT INTO usage_events (sessionId, inputTokens) VALUES ('s1', 10)")
        exec("INSERT INTO session_file_changes VALUES ('c1', 's1', 'src/Main.kt')")
        setVersion(29)
        assertEquals(29, version())
    }

    private fun Connection.snapshot(): Map<String, Int> =
        listOf("sessions", "messages", "projects", "memories", "usage_events", "session_file_changes")
            .associateWith { count(it) }

    @Test
    fun `29 to 30 adds tool_timings and keeps every existing row`() {
        val db = open()
        db.seedVersion29()
        val before = db.snapshot()
        assertTrue("seed must not be empty", before.values.all { it > 0 })

        AppDatabase.MIGRATION_29_30_SQL.forEach { sql -> db.exec(sql) }
        db.setVersion(30)

        assertEquals("upgrade left the database at 30", 30, db.version())
        assertEquals("every table keeps its rows", before, db.snapshot())
        assertEquals("Kept chat", db.firstString("SELECT title FROM sessions WHERE id='s1'"))
        assertEquals("hi there", db.firstString("SELECT text FROM messages WHERE id='m2'"))
        assertEquals("A fact", db.firstString("SELECT text FROM memories WHERE id='mem1'"))

        // The new table is empty, and accepts the row shape ToolTimingEntity declares.
        assertEquals(0, db.count("tool_timings"))
        db.exec(
            "INSERT INTO tool_timings (id, sessionId, toolName, durationMs, ok, operation, createdAt) " +
                "VALUES ('t1', 's1', 'shell', 1234, 1, 'build', 600)",
        )
        assertEquals(1234L, db.firstString("SELECT durationMs FROM tool_timings WHERE id='t1'")?.toLong())
        assertEquals("build", db.firstString("SELECT operation FROM tool_timings WHERE id='t1'"))
    }

    @Test
    fun `29 to 30 creates the two indices the entity declares`() {
        val db = open()
        db.seedVersion29()
        AppDatabase.MIGRATION_29_30_SQL.forEach { sql -> db.exec(sql) }

        val names = mutableSetOf<String>()
        db.createStatement().use { st ->
            st.executeQuery("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='tool_timings'").use { rs ->
                while (rs.next()) names += rs.getString(1)
            }
        }
        assertTrue("createdAt index missing: $names", "index_tool_timings_createdAt" in names)
        assertTrue("toolName index missing: $names", "index_tool_timings_toolName" in names)

        // The index must actually serve the query written against the table.
        val plan = buildString {
            db.createStatement().use { st ->
                st.executeQuery(
                    "EXPLAIN QUERY PLAN SELECT AVG(durationMs) FROM tool_timings WHERE toolName='shell' AND createdAt>=0",
                ).use { rs -> while (rs.next()) append(rs.getString("detail")).append(' ') }
            }
        }
        assertTrue("the timing query should use an index, plan was: $plan", plan.contains("INDEX", ignoreCase = true))
    }

    @Test
    fun `re-running the migration keeps the table and its rows`() {
        val db = open()
        db.seedVersion29()
        AppDatabase.MIGRATION_29_30_SQL.forEach { sql -> db.exec(sql) }
        db.exec(
            "INSERT INTO tool_timings (id, sessionId, toolName, durationMs, ok, operation, createdAt) " +
                "VALUES ('t1', 's1', 'read_file', 5, 1, 'read', 700)",
        )

        // Running the same statements again must not throw and must not lose rows.
        AppDatabase.MIGRATION_29_30_SQL.forEach { sql -> db.exec(sql) }

        assertEquals(1, db.count("tool_timings"))
        assertEquals(2, db.count("messages"))
    }
}
