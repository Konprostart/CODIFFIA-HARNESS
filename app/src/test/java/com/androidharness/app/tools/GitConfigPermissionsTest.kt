package com.androidharness.app.tools

import com.androidharness.app.data.env.ExecutionTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Git config permissions across the two execution tiers.
 *
 * The decision recorded here is the one the build already ships; the test exists so
 * a future change to the deployment model cannot silently narrow the file and break
 * every git command for Shizuku users, and so nobody "hardens" it without deciding.
 */
class GitConfigPermissionsTest {

    @Test
    fun `the app tier keeps its own copy private`() {
        assertEquals("600", GitConfigPermissions.requiredMode(ExecutionTier.APP_LINUX))
        assertEquals("600", GitConfigPermissions.requiredMode(ExecutionTier.TOYBOX))
        assertTrue(GitConfigPermissions.appCopyIsPrivate("600"))
        assertFalse(GitConfigPermissions.appCopyIsPrivate("644"))
    }

    @Test
    fun `the privileged tier needs a readable deployed copy`() {
        // Shizuku runs as the shell uid, which is group/other for this app's files.
        assertEquals("644", GitConfigPermissions.requiredMode(ExecutionTier.PRIVILEGED))
        assertTrue(GitConfigPermissions.privilegedTierCanRead("644"))
        assertTrue(GitConfigPermissions.privilegedTierCanRead("640"))
        assertFalse(GitConfigPermissions.privilegedTierCanRead("600"))
        assertFalse(GitConfigPermissions.privilegedTierCanRead("600x"))
    }

    @Test
    fun `a config that carries a secret is never widened`() {
        assertEquals("600", GitConfigPermissions.requiredMode(ExecutionTier.PRIVILEGED, carriesSecret = true))
    }

    @Test
    fun `the verdict tells an operator what to do`() {
        val private = GitConfigPermissions.verdict(ExecutionTier.PRIVILEGED, "600")
        assertTrue(private.contains("cannot read"))
        val readable = GitConfigPermissions.verdict(ExecutionTier.PRIVILEGED, "644")
        assertTrue(readable.contains("can read"))
        assertTrue(GitConfigPermissions.verdict(ExecutionTier.APP_LINUX, null).contains("unknown"))
    }
}
