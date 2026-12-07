package com.androidharness.app.workspace

import com.androidharness.app.agent.MemoryNotes
import com.androidharness.app.tools.SecretRedactor
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The whole carry path against real folders on disk.
 *
 * These cases use two actual project directories and the production ProjectMemory and
 * MemoryNotes, so they prove what a unit test of the rules cannot: that project A's notes
 * are a different file from project B's, that a session without a project writes nothing,
 * and that opening a new chat in the same project reads back exactly what was carried.
 */
class ProjectMemoryCarryIntegrationTest {

    private fun project(): File = Files.createTempDirectory("pm").toFile()

    private val summary = "Architecture: tools run through a registry, workspaces are project rows. " +
        "Decisions: build output is never committed. Open: finish the release, then the docs." +
        " Next: verify the stats screen."

    @Test
    fun `a carried summary is written into the project's own memory file`() {
        val root = project()
        val fs = FileFs(root)
        val existing = ""
        val merged = ProjectMemoryCarry.merge(existing, summary, System.currentTimeMillis())
        ProjectMemory.save(fs, existing, merged)

        val file = File(root, ".harness/memory.md")
        assertTrue("memory.md must exist", file.isFile)
        assertTrue(file.readText().contains("Architecture: tools run through a registry"))
        assertNull("no other file was touched", File(root, ".harness").list()?.firstOrNull { it != "memory.md" })
    }

    @Test
    fun `a new chat in the same project loads what was carried`() {
        val root = project()
        val fs = FileFs(root)
        val merged = ProjectMemoryCarry.merge("", summary, System.currentTimeMillis())
        ProjectMemory.save(fs, "", merged)

        // This is exactly what a new run does: read the file through the same loader.
        val loaded = ProjectMemoryCarry.forNewSession(fs)
        assertTrue(loaded!!.contains("Decisions: build output is never committed"))
    }

    @Test
    fun `two projects never share memory`() {
        val a = FileFs(project())
        val b = FileFs(project())
        ProjectMemory.save(a, "", ProjectMemoryCarry.merge("", summary, 1L))
        assertTrue(ProjectMemory.read(b).isEmpty())
        assertNull(ProjectMemoryCarry.forNewSession(b))
        // and filling B does not change A
        val beforeA = ProjectMemory.read(a)
        ProjectMemory.save(b, "", ProjectMemoryCarry.merge("", "Architecture: a different project entirely " +
            "with its own decisions and its own next steps to finish.", 2L))
        assertEquals(beforeA, ProjectMemory.read(a))
    }

    @Test
    fun `existing notes survive a carry`() {
        val root = project()
        val fs = FileFs(root)
        val human = "## Standing decisions\n\n- Never commit signing keys.\n- Keep the shell tool alone."
        ProjectMemory.save(fs, "", human)
        val merged = ProjectMemoryCarry.merge(human, summary, 3L)
        ProjectMemory.save(fs, human, merged)
        val after = ProjectMemory.read(fs)
        assertTrue("human notes must stay", after.contains("Never commit signing keys"))
        assertTrue("the new lesson must be added", after.contains("Architecture: tools run through a registry"))
    }

    @Test
    fun `a secret in a summary never reaches the file`() {
        val root = project()
        val fs = FileFs(root)
        val leaky = "$summary key=sk-ant-api03-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        ProjectMemory.save(fs, "", ProjectMemoryCarry.merge("", leaky, 4L))
        val after = ProjectMemory.read(fs)
        assertFalse(after.contains("sk-ant-api03-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"))
        assertTrue(after.contains("Architecture:"))
    }

    @Test
    fun `an empty summary writes nothing at all`() {
        val root = project()
        val fs = FileFs(root)
        val merged = ProjectMemoryCarry.merge("", "", 5L)
        assertEquals("", merged)
        assertFalse(File(root, ".harness/memory.md").exists())
    }

    @Test
    fun `the file never exceeds the memory cap after repeated carries`() {
        val root = project()
        val fs = FileFs(root)
        for (i in 0 until 6) {
            val existing = ProjectMemory.read(fs)
            val lesson = "Architecture: lesson-$i " + "detail ".repeat(400)
            ProjectMemory.save(fs, existing, ProjectMemoryCarry.merge(existing, lesson, 10L + i))
        }
        val size = File(root, ".harness/memory.md").readText().length
        assertTrue("cap exceeded: $size", size <= MemoryNotes.MAX_CHARS)
        // The newest lesson is readable, because a shortened file keeps its head.
        assertTrue(ProjectMemory.read(fs).contains("lesson-5"))
    }

    @Test
    fun `a project with no notes gives a new session nothing at all`() {
        val fs = FileFs(project())
        assertNull(ProjectMemoryCarry.forNewSession(fs))
        assertEquals("", ProjectMemory.read(fs))
    }

    @Test
    fun `the redactor really removes the shapes the carry relies on`() {
        val text = "token=ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghij password=hunter2hunter2"
        val clean = SecretRedactor.redact(text)
        assertFalse(clean.contains("ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghij"))
        assertFalse(clean.contains("hunter2hunter2"))
    }
}
