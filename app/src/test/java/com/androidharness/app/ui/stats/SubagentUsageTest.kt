package com.androidharness.app.ui.stats

import com.androidharness.app.data.db.SubagentUsagePojo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Usage of `task` calls is attributed, never added twice.
 *
 * The window totals come from `statsUsageBetween`, which sums every `usage_events` row once.
 * These tests pin the property that matters: grouping the delegated rows reproduces exactly
 * what the total already contains, so the screen can show a share without inflating it.
 */
class SubagentUsageTest {

    private fun row(call: String?, provider: String, model: String, input: Long, output: Long, requests: Long) =
        SubagentUsagePojo(call.orEmpty(), provider, model, input, output, requests)

    @Test
    fun `a plain request with no delegation produces no delegated rows`() {
        // Main-agent rows never reach this list: the DAO filters `subagentCallId IS NOT NULL`.
        assertTrue(subagentSpend(emptyList()).isEmpty())
    }

    @Test
    fun `one subagent is one entry with its tokens`() {
        val rows = listOf(row("call-1", "deepseek", "deepseek-chat", 1_200, 300, 2))
        val spend = subagentSpend(rows)
        assertEquals(1, spend.size)
        assertEquals(1_200, spend[0].input)
        assertEquals(300, spend[0].output)
        assertEquals(1_500, spend[0].total)
        assertEquals(2, spend[0].requests)
        assertEquals(listOf("deepseek · deepseek-chat"), spend[0].models)
    }

    @Test
    fun `several subagents stay separate and are ordered by spend`() {
        val rows = listOf(
            row("call-a", "openai", "gpt", 100, 10, 1),
            row("call-b", "openai", "gpt", 5_000, 400, 3),
            row("call-c", "groq", "llama", 800, 20, 1),
        )
        val spend = subagentSpend(rows)
        assertEquals(listOf("call-b", "call-c", "call-a"), spend.map { it.callId })
    }

    @Test
    fun `a call that switched models is merged but keeps both models`() {
        val rows = listOf(
            row("call-1", "openai", "gpt", 100, 10, 1),
            row("call-1", "anthropic", "claude", 900, 90, 1),
        )
        val spend = subagentSpend(rows)
        assertEquals(1, spend.size)
        assertEquals(1_000, spend[0].input)
        assertEquals(100, spend[0].output)
        assertEquals(2, spend[0].requests)
        assertEquals(listOf("anthropic · claude", "openai · gpt"), spend[0].models)
    }

    @Test
    fun `a row without attribution is dropped rather than invented`() {
        val rows = listOf(row("", "openai", "gpt", 10, 1, 1), row("call-1", "openai", "gpt", 20, 2, 1))
        assertEquals(listOf("call-1"), subagentSpend(rows).map { it.callId })
    }

    @Test
    fun `a delegated call that reported no tokens is kept with its request count`() {
        val spend = subagentSpend(listOf(row("call-1", "openai", "", 0, 0, 4)))
        assertEquals(1, spend.size)
        assertEquals(0, spend[0].total)
        assertEquals(4, spend[0].requests)
        // No model name means no claim about a model.
        assertTrue(spend[0].models.isEmpty())
    }

    @Test
    fun `delegated tokens never exceed the window total they came from`() {
        // The same rows the DAO sums twice: once for the total, once for the attribution.
        val delegated = listOf(
            row("call-1", "openai", "gpt", 1_000, 200, 2),
            row("call-2", "openai", "gpt", 500, 100, 1),
        )
        val mainAgentInput = 3_000L
        val mainAgentOutput = 400L
        // The DAO's rows, summed the way the totals query sums them.
        val windowTotal = delegated.sumOf { it.inputTokens + it.outputTokens } + mainAgentInput + mainAgentOutput
        val delegatedTotal = subagentSpend(delegated).sumOf { it.total }
        assertEquals(1_800, delegatedTotal)
        assertTrue(delegatedTotal <= windowTotal)
        assertEquals(1_800.0 / 5_200.0, delegationShare(delegatedTotal, windowTotal)!!, 1e-9)
    }

    @Test
    fun `a share is unknown, not zero, when there is nothing to divide by`() {
        assertNull(delegationShare(500, 0))
        assertNull(delegationShare(0, 1_000))
        assertNull(delegationShare(-1, 1_000))
        assertEquals(0.25, delegationShare(250, 1_000)!!, 1e-9)
    }
}
