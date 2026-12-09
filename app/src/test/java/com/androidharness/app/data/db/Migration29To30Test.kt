package com.androidharness.app.data.db

import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The 29 to 30 upgrade, run over a real SQLite file with real rows in it.
 *
 * This project builds its database with `exportSchema = false`, so Room's
 * `MigrationTestHelper` has no schema to check against. Instead the test creates a version 29
 * database with the tables the app had at 29, fills it the way a user's install is filled,
 * runs [AppDatabase.MIGRATION_29_30] over that file, and then asserts on the stored rows: the
 * point is that the data is still there, not that the SQL parsed.
 */
class Migration29To30Test {

    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** The open helper the app uses, pointed at a database file of this test's choosing. */
    private fun helper(name: String) = FrameworkSQLiteOpenHelperFactory().create(
        androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(29) {
                override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, old: Int, new: Int) = Unit
            })
            .noBackupDirectory(true)
            .build(),
    )

    /**
     * A version 29 database holding one of everything a user would have: a session, two
     * messages, a project, a memory, a usage total and a session file change.
     */
    private fun seedVersion29(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS sessions (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, " +
                "createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS messages (id TEXT NOT NULL PRIMARY KEY, sessionId TEXT NOT NULL, " +
                "role TEXT NOT NULL, text TEXT NOT NULL, createdAt INTEGER NOT NULL)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS projects (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, " +
                "kind TEXT NOT NULL, uri TEXT, lastUsedAt INTEGER NOT NULL)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS memories (id TEXT NOT NULL PRIMARY KEY, text TEXT NOT NULL, " +
                "category TEXT NOT NULL, scope TEXT NOT NULL, createdAt INTEGER NOT NULL)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS usage_events (rowId INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "sessionId TEXT NOT NULL, model TEXT, inputTokens INTEGER NOT NULL, outputTokens INTEGER NOT NULL)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS session_file_changes (id TEXT NOT NULL PRIMARY KEY, " +
                "sessionId TEXT NOT NULL, relPath TEXT NOT NULL, updatedAt INTEGER NOT NULL)",
        )

        db.execSQL("INSERT INTO sessions VALUES ('s1', 'Kept chat', 100, 200)")
        db.execSQL("INSERT INTO messages VALUES ('m1', 's1', 'USER', 'hello', 110)")
        db.execSQL("INSERT INTO messages VALUES ('m2', 's1', 'ASSISTANT', 'hi there', 120)")
        db.execSQL("INSERT INTO projects VALUES ('p1', 'Kept project', 'APP', NULL, 300)")
        db.execSQL("INSERT INTO memories VALUES ('mem1', 'A fact', 'FACT', 'GLOBAL', 400)")
        db.execSQL("INSERT INTO usage_events (sessionId, model, inputTokens, outputTokens) VALUES ('s1', 'm', 10, 20)")
        db.execSQL("INSERT INTO session_file_changes VALUES ('c1', 's1', 'src/Main.kt', 500)")
        db.setVersion(29)
        assertEquals(29, db.version)
    }

    private fun resources(db: androidx.sqlite.db.SupportSQLiteDatabase) = mapOf(
        "sessions" to count(db, "sessions"),
        "messages" to count(db, "messages"),
        "projects" to count(db, "projects"),
        "memories" to count(db, "memories"),
        "usage_events" to count(db, "usage_events"),
        "session_file_changes" to count(db, "session_file_changes"),
    )

    private fun count(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String): Int =
        db.query("SELECT COUNT(*) FROM $table").use { if (it.moveToFirst()) it.getInt(0) else 0 }

    @Test
    fun `29 to 30 adds tool_timings and keeps every existing row`() {
        val helper = helper("migration-29-30.db")
        val db = helper.writableDatabase
        seedVersion29(db)
        val before = resources(db)
        assertTrue("seed must not be empty", before.values.all { it > 0 })

        AppDatabase.MIGRATION_29_30.migrate(db)
        db.setVersion(30)

        assertEquals("upgrade left the database at 30", 30, db.version)
        // Every table the user already had still holds its rows.
        assertEquals(before, resources(db))
        assertEquals(2, count(db, "messages"))
        assertEquals("Kept chat", db.query("SELECT title FROM sessions WHERE id='s1'").use { it.moveToFirst(); it.getString(0) })
        assertEquals("hi there", db.query("SELECT text FROM messages WHERE id='m2'").use { it.moveToFirst(); it.getString(0) })
        assertEquals("A fact", db.query("SELECT text FROM memories WHERE id='mem1'").use { it.moveToFirst(); it.getString(0) })

        // The new table exists, is empty, and writes the row shape the entity declares.
        assertEquals(0, count(db, "tool_timings"))
        db.execSQL(
            "INSERT INTO tool_timings (id, sessionId, toolName, durationMs, ok, operation, createdAt) " +
                "VALUES ('t1', 's1', 'shell', 1234, 1, 'build', 600)",
        )
        db.query("SELECT durationMs, ok, operation FROM tool_timings WHERE id='t1'").use {
            assertTrue(it.moveToFirst())
            assertEquals(1234L, it.getLong(0))
            assertEquals(1, it.getInt(1))
            assertEquals("build", it.getString(2))
        }
        db.close()
    }

    @Test
    fun `29 to 30 creates the two indices the entity declares`() {
        val helper = helper("migration-indices.db")
        val db = helper.writableDatabase
        seedVersion29(db)

        AppDatabase.MIGRATION_29_30.migrate(db)

        val names = db.query("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='tool_timings'").use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        assertTrue("createdAt index missing: $names", names.contains("index_tool_timings_createdAt"))
        assertTrue("toolName index missing: $names", names.contains("index_tool_timings_toolName"))

        // The index must actually serve the one query written against it.
        val plan = db.query("EXPLAIN QUERY PLAN SELECT AVG(durationMs) FROM tool_timings WHERE toolName='shell' AND createdAt>=0")
            .use { cursor -> buildString { while (cursor.moveToNext()) append(cursor.getString(3)).append(' ') } }
        assertTrue("query should use an index, plan was: $plan", plan.contains("INDEX", ignoreCase = true))
        db.close()
    }

    @Test
    fun `re-running the migration on a database that already has the table keeps its rows`() {
        val helper = helper("migration-repeat.db")
        val db = helper.writableDatabase
        seedVersion29(db)
        AppDatabase.MIGRATION_29_30.migrate(db)
        db.execSQL(
            "INSERT INTO tool_timings (id, sessionId, toolName, durationMs, ok, operation, createdAt) " +
                "VALUES ('t1', 's1', 'read_file', 5, 1, 'read', 700)",
        )

        // A migration that runs twice must not throw and must not drop the timing rows.
        AppDatabase.MIGRATION_29_30.migrate(db)

        assertEquals(1, count(db, "tool_timings"))
        assertEquals(2, count(db, "messages"))
        db.close()
    }
}
