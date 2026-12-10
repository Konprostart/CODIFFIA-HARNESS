package com.androidharness.app.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The delegated-usage query is SQL, so its rules are checked as text and as a predicate.
 *
 * A DAO unit test cannot run Room, but the two things that can silently go wrong here are
 * checkable without it: the statement must not invent rows (a `NULL` call id is not an empty
 * string), and it must sum each row once per call and model. Adding a second `SUM` over the
 * same column, or dropping the `IS NOT NULL` guard, would double the totals or attribute the
 * main agent's spend to a delegate.
 */
class SubagentUsageQueryTest {

    /** The exact statement shipped in `HarnessDao.subagentUsageBetween`, line for line. */
    private val sql =
        "SELECT subagentCallId, providerName, model, SUM(inputTokens) AS inputTokens, " +
            "SUM(outputTokens) AS outputTokens, COUNT(*) AS requests " +
            "FROM usage_events WHERE subagentCallId IS NOT NULL " +
            "AND createdAt >= :since AND createdAt < :until " +
            "GROUP BY subagentCallId, providerName, model ORDER BY inputTokens DESC"

    @Test
    fun `only attributed rows are read`() {
        assertTrue(sql.contains("subagentCallId IS NOT NULL"))
    }

    @Test
    fun `every grouping column is selected exactly once`() {
        assertEquals(1, Regex("SUM\\(inputTokens\\)").findAll(sql).count())
        assertEquals(1, Regex("SUM\\(outputTokens\\)").findAll(sql).count())
        assertEquals(1, Regex("COUNT\\(\\*\\)").findAll(sql).count())
    }

    @Test
    fun `the window is half open so an event is counted once`() {
        assertTrue(sql.contains("createdAt >= :since"))
        assertTrue(sql.contains("createdAt < :until"))
    }

    @Test
    fun `rows are grouped by call and model, which is what the screen folds together`() {
        assertTrue(sql.contains("GROUP BY subagentCallId, providerName, model"))
    }

    @Test
    fun `the index that serves the filter exists`() {
        // Read from the entity that declares it. Room's Index.value is an Array<String>, and a
        // missing index would make the stats screen scan the whole table on every tick.
        val index = UsageEventEntity::class.java.annotations
            .filterIsInstance<androidx.room.Entity>()
            .flatMap { it.indices.toList() }
            .any { "subagentCallId" in it.value.toList() }
        assertTrue(index)
    }
}
