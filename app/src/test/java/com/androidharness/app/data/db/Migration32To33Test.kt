package com.androidharness.app.data.db

import java.sql.Connection
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 32 to 33 upgrade: which delegate spent an amount of tokens.
 *
 * Existing rows belong to the main agent, so the new column starts null and no count changes.
 * Run over a real SQLite file with usage rows in it, because that is what a user's install has.
 */
class Migration32To33Test {

    private fun open(): Connection = DriverManager.getConnection("jdbc:sqlite::memory:").apply { autoCommit = true }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.int(sql: String): Int =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getInt(1) } }

    /** The usage table as version 32 left it. */
    private fun Connection.create32() = exec(
        "CREATE TABLE usage_events (rowId INTEGER PRIMARY KEY AUTOINCREMENT, sessionId TEXT NOT NULL, " +
            "providerName TEXT NOT NULL, model TEXT NOT NULL, inputTokens INTEGER NOT NULL, " +
            "outputTokens INTEGER NOT NULL, cachedTokens INTEGER NOT NULL DEFAULT 0, " +
            "cacheWriteTokens INTEGER NOT NULL DEFAULT 0, createdAt INTEGER NOT NULL, turnId TEXT, " +
            "cacheReported INTEGER NOT NULL DEFAULT 0, usageReported INTEGER NOT NULL DEFAULT 1, " +
            "inputPrice REAL, cacheReadPrice REAL, cacheWritePrice REAL)",
    )

    @Test
    fun `existing rows survive and belong to no subagent`() {
        val db = open()
        db.create32()
        db.exec("INSERT INTO usage_events (sessionId, providerName, model, inputTokens, outputTokens, createdAt) VALUES ('s1','OpenAI','gpt-4o',120,80,100)")
        db.exec("INSERT INTO usage_events (sessionId, providerName, model, inputTokens, outputTokens, createdAt) VALUES ('s1','9Router','deepseek',10,20,200)")

        AppDatabase.MIGRATION_32_33_SQL.forEach { sql -> db.exec(sql) }

        assertEquals("rows preserved", 2, db.int("SELECT COUNT(*) FROM usage_events"))
        assertEquals("counts untouched", 120, db.int("SELECT inputTokens FROM usage_events WHERE model='gpt-4o'"))
        assertEquals("old rows are the main agent's", 2, db.int("SELECT COUNT(*) FROM usage_events WHERE subagentCallId IS NULL"))
    }

    @Test
    fun `a delegate's row is distinguishable from its parent's`() {
        val db = open()
        db.create32()
        AppDatabase.MIGRATION_32_33_SQL.forEach { sql -> db.exec(sql) }

        db.exec("INSERT INTO usage_events (sessionId, providerName, model, inputTokens, outputTokens, createdAt, subagentCallId) VALUES ('s1','OpenAI','gpt-4o',100,50,1,NULL)")
        db.exec("INSERT INTO usage_events (sessionId, providerName, model, inputTokens, outputTokens, createdAt, subagentCallId) VALUES ('s1','DeepSeek','deepseek-chat',10,20,2,'call-7')")

        assertEquals("main agent total", 150, db.int("SELECT SUM(inputTokens+outputTokens) FROM usage_events WHERE subagentCallId IS NULL"))
        assertEquals("delegate total", 30, db.int("SELECT SUM(inputTokens+outputTokens) FROM usage_events WHERE subagentCallId='call-7'"))
        assertEquals("both read together still add up once", 180, db.int("SELECT SUM(inputTokens+outputTokens) FROM usage_events"))
    }

    @Test
    fun `the index serves a per-delegate lookup`() {
        val db = open()
        db.create32()
        AppDatabase.MIGRATION_32_33_SQL.forEach { sql -> db.exec(sql) }
        val plan = buildString {
            db.createStatement().use { st ->
                st.executeQuery("EXPLAIN QUERY PLAN SELECT SUM(inputTokens) FROM usage_events WHERE subagentCallId='x'")
                    .use { rs -> while (rs.next()) append(rs.getString("detail")).append(' ') }
            }
        }
        assertTrue("a per-delegate read should use the index, plan was: $plan", plan.contains("INDEX", ignoreCase = true))
    }

    @Test
    fun `an empty table migrates cleanly`() {
        val db = open()
        db.create32()
        AppDatabase.MIGRATION_32_33_SQL.forEach { sql -> db.exec(sql) }
        assertEquals(0, db.int("SELECT COUNT(*) FROM usage_events"))
        assertEquals(1, db.int("SELECT COUNT(*) FROM pragma_table_info('usage_events') WHERE name='subagentCallId'"))
    }
}
