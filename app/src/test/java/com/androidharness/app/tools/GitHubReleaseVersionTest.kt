package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tag-versus-version rule in `github_release`, called directly on the tool so the test
 * cannot drift from the implementation. The tool refuses to publish, before creating
 * anything, when an APK's own versionName disagrees with the tag.
 */
class GitHubReleaseVersionTest {

    private val tool = GitHubReleaseTool(
        service = { null },
        repository = { null },
        token = { null },
    )

    @Test
    fun `a tag that names the APK version is accepted`() {
        assertTrue(tool.tagMatchesVersion("v1.0", "1.0"))
        assertTrue(tool.tagMatchesVersion("1.0", "1.0"))
        assertTrue(tool.tagMatchesVersion("V2.3.1", "2.3.1"))
        assertTrue(tool.tagMatchesVersion("v4", "4"))
    }

    @Test
    fun `trailing zeros do not count as a different version`() {
        // A plain string comparison would wrongly reject these.
        assertTrue(tool.tagMatchesVersion("v1.0", "1.0.0"))
        assertTrue(tool.tagMatchesVersion("v1.0.0", "1.0"))
        assertTrue(tool.tagMatchesVersion("v1.2", "1.2.0.0"))
    }

    @Test
    fun `a numeric tag that disagrees with the APK is refused`() {
        assertFalse(tool.tagMatchesVersion("v9.9", "1.0"))
        assertFalse(tool.tagMatchesVersion("v1.0", "1.1"))
        assertFalse(tool.tagMatchesVersion("v2", "1.0"))
        assertFalse(tool.tagMatchesVersion("v1.0.1", "1.0"))
    }

    @Test
    fun `build suffixes do not defeat the match`() {
        // "-debug" and "+41" are build metadata, not a different version.
        assertTrue(tool.tagMatchesVersion("v1.0", "1.0-debug"))
        assertTrue(tool.tagMatchesVersion("v1.0", "1.0+41"))
        assertTrue(tool.tagMatchesVersion("v1.0", "1.0-beta.2"))
    }

    @Test
    fun `a codename tag is left to the user`() {
        // Nothing numeric to compare, so a deliberate codename is not blocked.
        assertTrue(tool.tagMatchesVersion("release-candidate", "1.0"))
        assertTrue(tool.tagMatchesVersion("nightly", "1.0"))
    }

    @Test
    fun `whitespace around the tag does not defeat the match`() {
        assertTrue(tool.tagMatchesVersion("  v1.0  ", "1.0"))
        assertFalse(tool.tagMatchesVersion("  v7.7 ", "1.0"))
    }

    @Test
    fun `version parsing reads the numeric core only`() {
        assertEquals(listOf(1, 0), tool.versionParts("v1.0"))
        assertEquals(listOf(2, 3, 1), tool.versionParts("2.3.1-beta+7"))
        assertEquals(null, tool.versionParts("nightly"))
        assertEquals(null, tool.versionParts("1.x"))
    }
}
