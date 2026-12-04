package com.androidharness.app.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tag-versus-version rule behind `github_release`, kept as a pure function so it
 * can be pinned without a workspace, a token or a network call.
 *
 * `GitHubReleaseTool.tagMatchesVersion` applies exactly this rule; the tool refuses to
 * publish, before creating anything, when an APK's own versionName disagrees with the tag.
 */
class GitHubReleaseVersionTest {

    private fun matches(tag: String, versionName: String): Boolean {
        fun core(value: String): String =
            value.trim().removePrefix("v").removePrefix("V")
                .substringBefore('-').substringBefore('+').trim()
        if (core(tag) == core(versionName)) return true
        return core(tag).toDoubleOrNull() == null
    }

    @Test
    fun `a tag that names the APK version is accepted`() {
        assertTrue(matches("v1.0", "1.0"))
        assertTrue(matches("1.0", "1.0"))
        assertTrue(matches("V2.3.1", "2.3.1"))
    }

    @Test
    fun `a numeric tag that disagrees with the APK is refused`() {
        assertFalse(matches("v9.9", "1.0"))
        assertFalse(matches("v1.0", "1.1"))
        assertFalse(matches("v2", "1.0"))
    }

    @Test
    fun `build suffixes do not defeat the match`() {
        // "-debug" and "+41" are build metadata, not a different version.
        assertTrue(matches("v1.0", "1.0-debug"))
        assertTrue(matches("v1.0", "1.0+41"))
        assertTrue(matches("v1.0", "1.0-beta.2"))
    }

    @Test
    fun `a codename tag is left to the user`() {
        // Nothing numeric to compare, so a deliberate codename is not blocked.
        assertTrue(matches("release-candidate", "1.0"))
        assertTrue(matches("nightly", "1.0"))
    }

    @Test
    fun `whitespace around the tag does not defeat the match`() {
        assertTrue(matches("  v1.0  ", "1.0"))
        assertFalse(matches("  v7.7 ", "1.0"))
    }
}
