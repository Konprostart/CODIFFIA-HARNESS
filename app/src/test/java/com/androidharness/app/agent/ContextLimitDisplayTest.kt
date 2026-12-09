package com.androidharness.app.agent

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The window a Code run shows and budgets against, for the three settings a user can pick.
 *
 * The reported bug was that Unlimited still showed 1,000,000 and a 2,000,000 choice was
 * ignored in the Workspace ring. These cases pin the three numbers to the settings.
 */
class ContextLimitDisplayTest {

    @Test
    fun `one million stays one million`() {
        assertEquals(1_000_000, ChatContextPolicy.codeLimit(1_000_000, null, null, null))
    }

    @Test
    fun `two million is not capped by the app`() {
        assertEquals(2_000_000, ChatContextPolicy.codeLimit(2_000_000, null, null, null))
    }

    @Test
    fun `unlimited with no known window is never presented as a fixed app ceiling`() {
        // The ring needs a denominator, so it shows the app default; the run is bounded by
        // the model window, not by that number. The distinction lives in `ceiling`.
        val shown = ChatContextPolicy.codeLimit(ContextBudgetPolicy.UNLIMITED, null, null, null)
        assertEquals(com.androidharness.app.data.AppSettings.DEFAULT_MAX_CONTEXT, shown)
        // The budget path must not treat it as a configured ceiling: with a real window the
        // window wins, whatever the fallback is.
        assertEquals(128_000, ContextBudgetPolicy.ceiling(ContextBudgetPolicy.UNLIMITED, 128_000L, shown))
    }

    @Test
    fun `unlimited takes the model window when one is known`() {
        assertEquals(128_000, ChatContextPolicy.codeLimit(ContextBudgetPolicy.UNLIMITED, null, 128_000L, null))
        assertEquals(327_680, ChatContextPolicy.codeLimit(ContextBudgetPolicy.UNLIMITED, 327_680L, null, null))
        // The smallest known window wins, and it is below any configured ceiling.
        assertEquals(128_000, ChatContextPolicy.codeLimit(ContextBudgetPolicy.UNLIMITED, 327_680L, 128_000L, null))
    }

    @Test
    fun `a provider limit still caps a chosen setting`() {
        assertEquals(128_000, ChatContextPolicy.codeLimit(2_000_000, null, 128_000L, null))
        assertEquals(16_384, ChatContextPolicy.codeLimit(2_000_000, 16_384L, null, null))
        // A learned rejection is a real limit too.
        assertEquals(65_536, ChatContextPolicy.codeLimit(2_000_000, null, null, 65_536))
    }

    @Test
    fun `a catalog value below the trusted floor is ignored`() {
        // Some model lists put the reply cap in the context field; 8K must not cap the run.
        assertEquals(2_000_000, ChatContextPolicy.codeLimit(2_000_000, null, 8_000L, null))
    }

    @Test
    fun `the setting survives normalization at both ends`() {
        val d = com.androidharness.app.data.AppSettings.DEFAULT_MAX_CONTEXT
        assertEquals(1_000_000, ContextBudgetPolicy.normalize(1_000_000, d))
        assertEquals(2_000_000, ContextBudgetPolicy.normalize(2_000_000, d))
        assertEquals(ContextBudgetPolicy.UNLIMITED, ContextBudgetPolicy.normalize(ContextBudgetPolicy.UNLIMITED, d))
        // Out-of-range values fall back rather than silently removing the ceiling.
        assertEquals(d, ContextBudgetPolicy.normalize(-5, d))
        assertEquals(d, ContextBudgetPolicy.normalize(5_000_000, d))
    }

    @Test
    fun `unlimited never reaches a fixed ceiling through the run budget`() {
        // The run budget for Unlimited is the model window, never the user's number.
        assertEquals(128_000, ContextBudgetPolicy.ceiling(ContextBudgetPolicy.UNLIMITED, 128_000L, 1_000_000))
        assertEquals(2_000_000, ContextBudgetPolicy.ceiling(2_000_000, null, 1_000_000))
        // A real window below the choice still wins.
        assertEquals(65_536, ContextBudgetPolicy.ceiling(2_000_000, 65_536L, 1_000_000))
    }
}
