package com.androidharness.app.ui.stats

import com.androidharness.app.data.db.SessionEntity
import com.androidharness.app.data.db.StatsUsagePojo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-project rollup.
 *
 * These cases pin the two things that make a number trustworthy: it is derived from the
 * usage rows already in the window, and a session with no project is left out instead of
 * being attributed to whichever project came first.
 */
class ProjectStatsTest {

    private fun session(id: String, projectId: String?) =
        SessionEntity(id = id, title = id, createdAt = 0, updatedAt = 0, projectId = projectId)

    private fun row(sessionId: String, model: String, input: Long, output: Long, cached: Long = 0) =
        StatsUsagePojo(
            sessionId = sessionId, providerName = "openrouter", model = model,
            inputTokens = input, outputTokens = output, cachedTokens = cached, cacheWriteTokens = 0, requests = 1,
        )

    @Test
    fun `two projects keep their own totals`() {
        val rows = listOf(
            row("s1", "model-a", 1_000, 200),
            row("s2", "model-a", 500, 100),
            row("s3", "model-b", 4_000, 800),
        )
        val sessions = listOf(session("s1", "p1"), session("s2", "p1"), session("s3", "p2"))
        val result = projectStats(rows, sessions, listOf("p1" to "Alpha", "p2" to "Beta"))
        assertEquals(2, result.size)
        val alpha = result.first { it.projectId == "p1" }
        val beta = result.first { it.projectId == "p2" }
        assertEquals(1_500, alpha.bundle.input)
        assertEquals(300, alpha.bundle.output)
        assertEquals(2, alpha.bundle.sessionCount)
        assertEquals(4_000, beta.bundle.input)
        assertEquals(800, beta.bundle.output)
        assertEquals(1, beta.bundle.sessionCount)
    }

    @Test
    fun `a session with no project is never attributed to one`() {
        val rows = listOf(row("s1", "m", 100, 10), row("chat", "m", 9_000, 900))
        val sessions = listOf(session("s1", "p1"), session("chat", null))
        val result = projectStats(rows, sessions, listOf("p1" to "Alpha"))
        assertEquals(1, result.size)
        // The chat's usage is nowhere, not merged into Alpha.
        assertEquals(100, result.single().bundle.input)
    }

    @Test
    fun `a project with no usage is absent, never a zero row`() {
        val rows = listOf(row("s1", "m", 100, 10))
        val sessions = listOf(session("s1", "p1"))
        val result = projectStats(rows, sessions, listOf("p1" to "Alpha", "p2" to "Empty"))
        assertEquals(listOf("p1"), result.map { it.projectId })
    }

    @Test
    fun `a usage row for an unknown session is ignored`() {
        val rows = listOf(row("ghost", "m", 500, 50), row("s1", "m", 100, 10))
        val sessions = listOf(session("s1", "p1"))
        val result = projectStats(rows, sessions, listOf("p1" to "Alpha"))
        assertEquals(100, result.single().bundle.input)
    }

    @Test
    fun `cached input is carried when the rows have it`() {
        val rows = listOf(row("s1", "m", 1_000, 100, cached = 750))
        val sessions = listOf(session("s1", "p1"))
        val result = projectStats(rows, sessions, listOf("p1" to "Alpha"))
        assertEquals(750, result.single().bundle.cached)
        // Fresh input excludes what was cached, as the main card already does.
        assertEquals(250, result.single().bundle.freshInput)
    }

    @Test
    fun `spend by model stays per project`() {
        val rows = listOf(
            row("s1", "big-model", 10_000, 500),
            row("s2", "small-model", 1_000, 100),
        )
        val sessions = listOf(session("s1", "p1"), session("s2", "p1"))
        val models = projectStats(rows, sessions, listOf("p1" to "Alpha")).single().byModel
        assertEquals(2, models.size)
        assertEquals("big-model", models.first().model)
        assertTrue(models.first().totalTokens > models.last().totalTokens)
    }

    @Test
    fun `projects are ordered by their busiest totals`() {
        val rows = listOf(row("s1", "m", 100, 10), row("s2", "m", 5_000, 500))
        val sessions = listOf(session("s1", "quiet"), session("s2", "busy"))
        val order = projectStats(rows, sessions, listOf("quiet" to "Quiet", "busy" to "Busy")).map { it.projectId }
        assertEquals(listOf("busy", "quiet"), order)
    }

    @Test
    fun `no rows and no projects produce an empty list, not a fake entry`() {
        assertTrue(projectStats(emptyList(), emptyList(), emptyList()).isEmpty())
        assertTrue(projectStats(emptyList(), listOf(session("s1", "p1")), listOf("p1" to "Alpha")).isEmpty())
        assertTrue(projectStats(listOf(row("s1", "m", 1, 1)), emptyList(), listOf("p1" to "Alpha")).isEmpty())
    }
}
