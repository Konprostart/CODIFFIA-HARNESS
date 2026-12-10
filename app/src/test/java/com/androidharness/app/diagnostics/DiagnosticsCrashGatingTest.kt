package com.androidharness.app.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two switches that decide whether a crash is kept.
 *
 * Catching a crash and keeping its file are separate decisions: the handler is installed on
 * every start because a crash with no handler leaves nothing to diagnose, and only the file is
 * gated by the user's choice. These cases pin which combinations keep a file.
 */
class DiagnosticsCrashGatingTest {

    @Test
    fun `nothing is kept while diagnostics is off`() {
        assertFalse("off by default: no files", shouldStoreCrash(diagnosticsEnabled = false, crashReportsEnabled = true))
        assertFalse(shouldStoreCrash(false, false))
    }

    @Test
    fun `a file is kept only when both switches are on`() {
        assertTrue(shouldStoreCrash(diagnosticsEnabled = true, crashReportsEnabled = true))
        assertFalse("crash collection can be turned off on its own", shouldStoreCrash(true, false))
    }

    @Test
    fun `turning diagnostics off later does not imply deleting what is stored`() {
        // The gate only decides whether a NEW file is written; the pruning and delete actions
        // are separate and only run when the user asks for them.
        assertFalse(shouldStoreCrash(diagnosticsEnabled = false, crashReportsEnabled = true))
        assertTrue("re-enabling keeps working with the files already there", shouldStoreCrash(true, true))
    }
}
