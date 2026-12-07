package com.androidharness.app.agent

import com.androidharness.app.data.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unlimited and the real window.
 *
 * A setting may raise what the app allows; it can never raise what the model accepts.
 * These cases pin that order, because getting it backwards would send a request a
 * provider must reject.
 */
class ContextBudgetTest {

    private val k = 1_000

    // --- the stored value --------------------------------------------------------

    @Test
    fun `zero is the unlimited marker`() {
        assertTrue(ContextBudgetPolicy.isUnlimited(ContextBudgetPolicy.UNLIMITED))
        assertFalse(ContextBudgetPolicy.isUnlimited(1))
        assertEquals(0, ContextBudgetPolicy.UNLIMITED)
    }

    @Test
    fun `a stored value outside the fixed range falls back, never silently unlimits`() {
        assertEquals(ContextBudgetPolicy.UNLIMITED, ContextBudgetPolicy.normalize(0, AppSettings.DEFAULT_MAX_CONTEXT))
        assertEquals(131_072, ContextBudgetPolicy.normalize(131_072, AppSettings.DEFAULT_MAX_CONTEXT))
        // A stray small or huge number must not become "no ceiling".
        assertEquals(AppSettings.DEFAULT_MAX_CONTEXT, ContextBudgetPolicy.normalize(5_000, AppSettings.DEFAULT_MAX_CONTEXT))
        assertEquals(AppSettings.DEFAULT_MAX_CONTEXT, ContextBudgetPolicy.normalize(-1, AppSettings.DEFAULT_MAX_CONTEXT))
        assertEquals(AppSettings.DEFAULT_MAX_CONTEXT, ContextBudgetPolicy.normalize(9_000_000, AppSettings.DEFAULT_MAX_CONTEXT))
    }

    @Test
    fun `the fixed limits a user may choose keep working`() {
        for (value in listOf(32_768, 65_536, 131_072, 262_144, 400_000, 1_000_000, 2_000_000)) {
            assertEquals(value, ContextBudgetPolicy.normalize(value, AppSettings.DEFAULT_MAX_CONTEXT))
        }
    }

    // --- Code budgets -------------------------------------------------------------

    @Test
    fun `unlimited takes the model window instead of a user number`() {
        assertEquals(128 * k, ChatContextPolicy.codeLimit(0, null, 128_000L, null))
        assertEquals(200 * k, ChatContextPolicy.codeLimit(0, null, 200_000L, null))
        assertEquals(1_000 * k, ChatContextPolicy.codeLimit(0, null, 1_000_000L, null))
    }

    @Test
    fun `unlimited still honours the smaller of server and learned limits`() {
        assertEquals(64 * k, ChatContextPolicy.codeLimit(0, 64_000L, 200_000L, null))
        assertEquals(32 * k, ChatContextPolicy.codeLimit(0, null, 200_000L, 32_000))
        assertEquals(48 * k, ChatContextPolicy.codeLimit(0, 128_000L, 200_000L, 48_000))
    }

    @Test
    fun `unlimited with no known window uses the default rather than an unbounded number`() {
        assertEquals(AppSettings.DEFAULT_MAX_CONTEXT, ChatContextPolicy.codeLimit(0, null, null, null))
        // A catalog value below the trusted floor is a reply cap, not a window.
        assertEquals(AppSettings.DEFAULT_MAX_CONTEXT, ChatContextPolicy.codeLimit(0, null, 4_000L, null))
    }

    @Test
    fun `a fixed limit stays the ceiling even when the model is larger`() {
        assertEquals(131_072, ChatContextPolicy.codeLimit(131_072, null, 1_000_000L, null))
        // and the model still lowers it when it is smaller
        assertEquals(128 * k, ChatContextPolicy.codeLimit(2_000_000, null, 128_000L, null))
    }

    @Test
    fun `moving from a million token model to a 128K model lowers the budget`() {
        val big = ChatContextPolicy.codeLimit(0, null, 1_000_000L, null)
        val small = ChatContextPolicy.codeLimit(0, null, 128_000L, null)
        assertEquals(1_000 * k, big)
        assertEquals(128 * k, small)
        assertTrue(small < big)
    }

    // --- Chat keeps its own ceiling -------------------------------------------------

    @Test
    fun `chat keeps its 250K room when the user chose unlimited`() {
        assertEquals(250 * k, ChatContextPolicy.limit(0, 1_000_000L, local = false))
    }

    @Test
    fun `chat is lowered by a smaller model but not by the code setting`() {
        // A smaller model window always lowers Chat.
        assertEquals(128 * k, ChatContextPolicy.limit(0, 128_000L, local = false))
        // Chat's own ceiling is independent of the Code context setting, as before.
        assertEquals(250 * k, ChatContextPolicy.limit(131_072, 1_000_000L, local = false))
    }

    @Test
    fun `a local model with unlimited uses the window it was started with`() {
        assertEquals(32 * k, ChatContextPolicy.limit(0, 32_000L, local = true))
        // no reported window: chat's own room still bounds it
        assertEquals(250 * k, ChatContextPolicy.limit(0, null, local = true))
    }

    // --- the run budget -------------------------------------------------------------

    @Test
    fun `the run limit agrees with the code budget`() {
        assertEquals(128 * k, ChatContextPolicy.runLimit(false, 0, 128_000L, null, local = false))
        assertEquals(128 * k, ChatContextPolicy.runLimit(true, 0, 128_000L, null, local = false))
    }

    @Test
    fun `unlimited never produces a value a provider would reject as absurd`() {
        for (window in listOf(128_000L, 200_000L, 1_000_000L, 2_000_000L)) {
            val limit = ChatContextPolicy.codeLimit(0, null, window, null)
            assertEquals(window.toInt(), limit)
            assertTrue(limit < Int.MAX_VALUE)
        }
    }
}
