package com.androidharness.app.workspace

import com.androidharness.app.agent.MemoryNotes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Carrying a session's learning into the project's notes.
 *
 * The rules that matter are all here: a summary is added and never replaces what the
 * project already holds, a secret cannot travel into memory, an empty or repeated
 * summary writes nothing, and the file stays inside its cap.
 */
class ProjectMemoryCarryTest {

    private val now = 1_700_000_000_000L
    private val summary = "Architecture: the app keeps tools in a registry and workspaces in a project row. " +
        "Decisions: mapbox replaced with a canvas renderer. Open: tests for the remote path, then the release." +
        " Next: wire the stats screen to project ids."

    // --- what is worth carrying ---------------------------------------------------

    @Test
    fun `a real summary is worth carrying`() {
        assertTrue(ProjectMemoryCarry.worthCarrying(summary))
    }

    @Test
    fun `an empty, tiny or wordless summary is refused`() {
        assertFalse(ProjectMemoryCarry.worthCarrying(""))
        assertFalse(ProjectMemoryCarry.worthCarrying("   \n\n  "))
        assertFalse(ProjectMemoryCarry.worthCarrying("short note"))
        // Too few letters: headings and separators alone are not a lesson.
        assertFalse(ProjectMemoryCarry.worthCarrying("--- --- --- 12345 67890 --- --- --- 12345 67890 --- --- --- 12345"))
    }

    // --- merging -------------------------------------------------------------------

    @Test
    fun `the summary is appended under a dated heading`() {
        val existing = "## Existing notes\n\nKeep the shell tool alone."
        val merged = ProjectMemoryCarry.merge(existing, summary, now)
        assertTrue(merged.startsWith(existing))
        assertTrue(merged.contains(ProjectMemoryCarry.HEADING))
        assertTrue(merged.contains("Architecture:"))
    }

    @Test
    fun `existing project notes are never replaced by the summary`() {
        val existing = "## Decisions\n\n- Use Room, not files.\n- Signing key is not in the repo."
        val merged = ProjectMemoryCarry.merge(existing, summary, now)
        assertTrue("the earlier text must survive verbatim", merged.contains(existing.trim()))
    }

    @Test
    fun `an empty or repeated summary leaves the file untouched`() {
        val existing = "## Notes\n\nSomething."
        assertEquals(existing, ProjectMemoryCarry.merge(existing, "", now))
        assertEquals(existing, ProjectMemoryCarry.merge(existing, "tiny", now))
        val once = ProjectMemoryCarry.merge(existing, summary, now)
        // Carrying the same lesson again must not grow the file.
        assertEquals(once, ProjectMemoryCarry.merge(once, summary, now + 1000))
    }

    @Test
    fun `the file never grows past the memory cap`() {
        val huge = "Architecture: " + "detail ".repeat(2_000)
        var content = "## Notes\n\nexisting"
        repeat(6) { i -> content = ProjectMemoryCarry.merge(content, "$huge run $i", now + i) }
        assertTrue("cap exceeded: ${content.length} > ${MemoryNotes.MAX_CHARS}", content.length <= MemoryNotes.MAX_CHARS)
    }

    @Test
    fun `the newest learning survives when the cap trims`() {
        // Three different lessons, each long enough to push the file to its cap.
        var content = "## Notes\n\nold"
        repeat(3) { i ->
            // Each lesson opens with its own marker, which is what survives a trim.
            val lesson = "Architecture: lesson-marker-$i " + "detail ".repeat(500)
            content = ProjectMemoryCarry.merge(content, lesson, now + i)
        }
        assertTrue("the newest lesson must survive a trim", content.contains("lesson-marker-2"))
        assertTrue(content.length <= MemoryNotes.MAX_CHARS)
    }

    // --- secrets -------------------------------------------------------------------

    @Test
    fun `credentials in a summary never reach project memory`() {
        val leaky = summary + " The key is sk-ant-api03-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 and the token " +
            "ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghij and password=hunter2hunter2."
        val merged = ProjectMemoryCarry.merge("", leaky, now)
        assertFalse("an API key leaked", merged.contains("sk-ant-api03-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"))
        assertFalse("a GitHub token leaked", merged.contains("ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghij"))
        assertFalse("a password leaked", merged.contains("hunter2hunter2"))
        // The lesson itself is still there.
        assertTrue(merged.contains("Architecture:"))
    }

    @Test
    fun `a block is dated and carries only the summary`() {
        val block = ProjectMemoryCarry.block(summary, now)
        assertTrue(block.startsWith(ProjectMemoryCarry.HEADING))
        assertTrue(block.contains("2023-11-14"))
        assertFalse(block.contains("user:"))
        assertFalse(block.contains("assistant:"))
    }

    @Test
    fun `one summary cannot take the whole cap, and says when it was shortened`() {
        val huge = "Architecture: Opening line that matters. " + "x".repeat(10_000)
        val block = ProjectMemoryCarry.block(huge, now)
        assertTrue(block.length <= ProjectMemoryCarry.MAX_SUMMARY_CHARS + 200)
        // The opening is kept: a summary leads with what it is about.
        assertTrue(block.contains("Opening line that matters"))
        assertTrue(block.contains(ProjectMemoryCarry.MARKER.trim()))
    }

    // --- what a new session sees ----------------------------------------------------

    @Test
    fun `an empty project gives a new session nothing`() {
        // Reading a project with no notes is a null, not an empty block of text.
        assertNull(MemoryNotes.load(""))
        assertNull(MemoryNotes.load("   "))
    }

    @Test
    fun `a carried summary is what a new session loads`() {
        val merged = ProjectMemoryCarry.merge("", summary, now)
        val loaded = MemoryNotes.load(merged)
        assertEquals(merged.trim(), loaded)
    }
}
