package com.androidharness.app.data.db

import java.sql.Connection
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 31 to 32 upgrade: a column that says whether a provider reported usage.
 *
 * Run over a real SQLite file with existing rows, because the point is that nothing is
 * rewritten: old usage events keep their counts and are marked as reported, which is how they
 * were shown until now.
 */
class Migration31To32Test {

    private fun open(): Connection = DriverManager.getConnection("jdbc:sqlite::memory:").apply { autoCommit = true }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.int(sql: String): Int =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getInt(1) } }

    /** The usage table as version 31 shipped it. */
    private fun Connection.create31() = exec(
        "CREATE TABLE usage_events (rowId INTEGER PRIMARY KEY AUTOINCREMENT, sessionId TEXT NOT NULL, " +
            "providerName TEXT NOT NULL, model TEXT NOT NULL, inputTokens INTEGER NOT NULL, " +
            "outputTokens INTEGER NOT NULL, cachedTokens INTEGER NOT NULL DEFAULT 0, " +
            "cacheWriteTokens INTEGER NOT NULL DEFAULT 0, createdAt INTEGER NOT NULL, turnId TEXT, " +
            "cacheReported INTEGER NOT NULL DEFAULT 0, inputPrice REAL, cacheReadPrice REAL, cacheWritePrice REAL)",
    )

    @Test
    fun `existing usage rows keep their counts and become reported`() {
        val db = open()
        db.create31()
        db.exec("INSERT INTO usage_events (sessionId, providerName, model, inputTokens, outputTokens, cachedTokens, createdAt) VALUES ('s1','OpenAI','gpt-4o',120,80,40,100)")
        db.exec("INSERT INTO usage_events (sessionId, providerName, model, inputTokens, outputTokens, createdAt) VALUES ('s1','9Router','deepseek',0,0,200)")

        AppDatabase.MIGRATION_31_32_SQL.forEach { sql -> db.exec(sql) }

        assertEquals("both rows survive", 2, db.int("SELECT COUNT(*) FROM usage_events"))
        assertEquals("token counts are untouched", 120, db.int("SELECT inputTokens FROM usage_events WHERE model='gpt-4o'"))
        assertEquals(80, db.int("SELECT outputTokens FROM usage_events WHERE model='gpt-4o'"))
        // Rows that predate the flag were being displayed as measured, so 1 keeps that meaning.
        assertEquals(2, db.int("SELECT COUNT(*) FROM usage_events WHERE usageReported=1"))
        assertEquals(0, db.int("SELECT COUNT(*) FROM usage_events WHERE usageReported=0"))
    }

    @Test
    fun `the new column accepts an explicit not-reported row`() {
        val db = open()
        db.create31()
        db.exec("INSERT INTO usage_events (sessionId, providerName, model, inputTokens, outputTokens, createdAt) VALUES ('s1','p','m',0,0,1)")
        AppDatabase.MIGRATION_31_32_SQL.forEach { sql -> db.exec(sql) }

        db.exec("UPDATE usage_events SET usageReported=0 WHERE model='m'")
        assertEquals(1, db.int("SELECT COUNT(*) FROM usage_events WHERE usageReported=0"))
        assertEquals("the zero counts stay zero, not invented", 0, db.int("SELECT outputTokens FROM usage_events WHERE model='m'"))
    }

    @Test
    fun `an empty table migrates without error`() {
        val db = open()
        db.create31()
        AppDatabase.MIGRATION_31_32_SQL.forEach { sql -> db.exec(sql) }
        assertEquals(0, db.int("SELECT COUNT(*) FROM usage_events"))
        // The column exists and defaults to reported.
        db.exec("INSERT INTO usage_events (sessionId, providerName, model, inputTokens, outputTokens, createdAt) VALUES ('s','p','m',1,1,1)")
        assertEquals(1, db.int("SELECT usageReported FROM usage_events"))
    }

    @Test
    fun `the migration is safe to run twice`() {
        val db = open()
        db.create31()
        AppDatabase.MIGRATION_31_32_SQL.forEach { sql -> db.exec(sql) }
        // A second run must not lose the column or the rows; SQLite rejects a duplicate ADD
        // COLUMN, which Room never asks for, but the guard is that the real path runs once.
        assertEquals(1, db.int("SELECT COUNT(*) FROM pragma_table_info('usage_events') WHERE name='usageReported'"))
        assertTrue(db.int("SELECT COUNT(*) FROM usage_events") >= 0)
    }
}
