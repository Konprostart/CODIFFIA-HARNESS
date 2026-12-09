package com.androidharness.app.diagnostics

import com.androidharness.app.tools.SecretRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the Diagnostics screen claims, and what the crash reporter is allowed to do.
 *
 * Each rule is a pure function so the claim can be checked without a device: the screen only
 * shows what lives here.
 */
class DiagnosticsHealthTest {

    // --- crash collection -----------------------------------------------------------

    @Test
    fun `a crash is kept only when both switches are on`() {
        assertTrue(shouldStoreCrash(diagnosticsEnabled = true, crashReportsEnabled = true))
        assertFalse("master off means nothing is recorded", shouldStoreCrash(false, true))
        assertFalse("crash collection off means no crash files", shouldStoreCrash(true, false))
        assertFalse(shouldStoreCrash(false, false))
    }

    // --- provider -------------------------------------------------------------------

    @Test
    fun `a provider with no saved key is not configured`() {
        assertEquals(HealthState.NOT_CONFIGURED, providerHealth(false, null, null, null))
    }

    @Test
    fun `a saved provider that was never tried is untested, not working`() {
        assertEquals(HealthState.UNTESTED, providerHealth(configured = true, lastOk = null, lastAt = null, error = null))
    }

    @Test
    fun `an answered request is working and a rejection is failed`() {
        assertEquals(HealthState.WORKING, providerHealth(true, lastOk = true, lastAt = 1L, error = null))
        assertEquals(HealthState.FAILED, providerHealth(true, lastOk = false, lastAt = 1L, error = "401"))
    }

    @Test
    fun `an error wins over an earlier success`() {
        assertEquals(HealthState.FAILED, providerHealth(true, lastOk = true, lastAt = 2L, error = "timeout"))
    }

    // --- agent ----------------------------------------------------------------------

    @Test
    fun `a live run is running even when the last one failed`() {
        assertEquals(AgentState.RUNNING, agentState(running = true, waiting = false, lastFailed = true))
    }

    @Test
    fun `an open question is waiting, and a failed run is not idle`() {
        assertEquals(AgentState.WAITING, agentState(running = false, waiting = true, lastFailed = false))
        assertEquals(AgentState.FAILED, agentState(running = false, waiting = false, lastFailed = true))
        assertEquals(AgentState.IDLE, agentState(running = false, waiting = false, lastFailed = false))
    }

    // --- stall detection ------------------------------------------------------------

    @Test
    fun `a finished process is never reported as stalled`() {
        val w = stallWarning(running = false, lastOutputAt = 0L, now = 10_000_000L, thresholdMs = 1_000L)
        assertFalse(w.stalled)
        assertEquals("Finished.", w.reason)
    }

    @Test
    fun `a running process with no output yet gets no warning`() {
        val w = stallWarning(running = true, lastOutputAt = null, now = 10_000_000L, thresholdMs = 1_000L)
        assertFalse("no evidence of a stall yet", w.stalled)
    }

    @Test
    fun `a quiet running process is flagged with its measured silence`() {
        val now = 1_000_000L
        val w = stallWarning(running = true, lastOutputAt = now - 10 * 60_000L, now = now, thresholdMs = 5 * 60_000L)
        assertTrue(w.stalled)
        assertEquals(10 * 60_000L, w.quietForMs)
        assertTrue("the reason states the measurement", w.reason.contains("10m"))
    }

    @Test
    fun `recent output is not a stall`() {
        val now = 1_000_000L
        val w = stallWarning(running = true, lastOutputAt = now - 1_000L, now = now, thresholdMs = 5 * 60_000L)
        assertFalse(w.stalled)
    }

    // --- durations ------------------------------------------------------------------

    @Test
    fun `durations read as a person writes them`() {
        assertEquals("500ms", formatDuration(500))
        assertEquals("1.5s", formatDuration(1_500))
        assertEquals("2m 5s", formatDuration(125_000))
    }

    @Test
    fun `the slow threshold is one number in one place`() {
        assertTrue(isSlow(5 * 60_000L))
        assertFalse(isSlow(5 * 60_000L - 1))
    }

    // --- export safety --------------------------------------------------------------

    @Test
    fun `an exported report never carries a token or a password`() {
        val raw = """
            [Crash]
            java.io.IOException: failed
                at com.example.Call(auth=Bearer sk-live-abcdef1234567890)
            [Provider]
            Authorization: Bearer abcdef1234567890abcdef
            api_key = "sk-ant-0123456789abcdef"
            db_password: hunter2
            -----BEGIN OPENSSH PRIVATE KEY-----
            b3BlbnNzaC1rZXktdjEAAAAA
        """.trimIndent()

        val out = DiagnosticsExport.redact(raw)

        assertFalse("bearer token leaked", out.contains("sk-live-abcdef1234567890"))
        assertFalse("raw bearer leaked", out.contains("abcdef1234567890abcdef"))
        assertFalse("api key leaked", out.contains("sk-ant-0123456789abcdef"))
        assertFalse("password leaked", out.contains("hunter2"))
        // The structure survives, so the report is still readable.
        assertTrue(out.contains("IOException"))
    }

    @Test
    fun `the redactor used by the export is the app's own`() {
        assertEquals(SecretRedactor.redact("token=abc"), DiagnosticsExport.redact("token=abc"))
    }
}
