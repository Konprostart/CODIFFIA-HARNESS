package com.androidharness.app.data.backup

import com.androidharness.app.data.WorkspaceFileHistory
import com.androidharness.app.data.WorkspaceFileHistory.FileVersion
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Restoring checkpoint records into a new project.
 *
 * The archive names old sessions; a restored project has its own, so each record is mapped
 * onto the chat that now owns it. An id that already exists is never rewritten.
 */
class ProjectBackupCheckpointRestoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun record(id: String, session: String, workspace: String = "/old/phone/ws", path: String = "src/Main.kt") =
        FileVersion(
            id = id, sessionId = session, workspace = workspace, path = path,
            sha256 = "b".repeat(64), bytes = 10, createdAt = 1_000, reason = "after edit_file",
        )

    private fun store(name: String): Pair<WorkspaceFileHistory, File> {
        val dir = File(tmp.root, name).apply { mkdirs() }
        return WorkspaceFileHistory(dir) to dir
    }

    private fun seed(dir: File, record: FileVersion, content: String) {
        dir.resolve("${record.id}.json").writeText(String(WorkspaceFileHistory.encode(record)))
        dir.resolve("${record.id}.gz").writeBytes(content.toByteArray())
    }

    @Test
    fun `a restored project maps each record onto its own chat`() = runBlocking {
        val (source, sourceDir) = store("source")
        seed(sourceDir, record("v1", "old-a"), "one")
        seed(sourceDir, record("v2", "old-b"), "two")

        val (target, targetDir) = store("target")
        val written = target.importFrom(
            source.snapshot(listOf("old-a", "old-b")),
            mapOf("old-a" to "new-a", "old-b" to "new-b"),
            "/new/phone/ws",
        )

        assertEquals(2, written)
        val a = target.snapshot(listOf("new-a"))
        val b = target.snapshot(listOf("new-b"))
        assertEquals(1, a.size)
        assertEquals(1, b.size)
        assertEquals("one", String(a.single().payload!!))
        assertEquals("two", String(b.single().payload!!))
    }

    @Test
    fun `the workspace path follows the project to its new home`() = runBlocking {
        val (source, sourceDir) = store("source")
        seed(sourceDir, record("v1", "old"), "x")
        val (target, _) = store("target")
        target.importFrom(source.snapshot(listOf("old")), mapOf("old" to "new"), "/new/phone/ws")

        val restored = target.snapshot(listOf("new")).single().version
        assertEquals("/new/phone/ws", restored.workspace)
        assertEquals("new", restored.sessionId)
        assertEquals("v1", restored.id)
    }

    @Test
    fun `an existing record is never overwritten`() = runBlocking {
        val (source, sourceDir) = store("source")
        seed(sourceDir, record("v1", "old"), "from-archive")
        val (target, targetDir) = store("target")
        // The same id is already present on this phone with different content.
        seed(targetDir, record("v1", "existing"), "already-here")

        val written = target.importFrom(source.snapshot(listOf("old")), mapOf("old" to "new"), "/new/ws")

        assertEquals(0, written)
        assertEquals("already-here", File(targetDir, "v1.gz").readText())
    }

    @Test
    fun `a record whose session is not in the mapping is skipped`() = runBlocking {
        val (source, sourceDir) = store("source")
        seed(sourceDir, record("v1", "old"), "x")
        val (target, targetDir) = store("target")
        val written = target.importFrom(source.snapshot(listOf("old")), mapOf("something-else" to "new"), "/new/ws")
        assertEquals(0, written)
        assertFalse(File(targetDir, "v1.json").exists())
    }

    @Test
    fun `the restored records are visible through the history store`() = runBlocking {
        val (source, sourceDir) = store("source")
        seed(sourceDir, record("v1", "old", path = "res/strings.xml"), "payload")
        val (target, _) = store("target")
        target.importFrom(source.snapshot(listOf("old")), mapOf("old" to "new"), "/new/ws")

        // What file_history lists for the restored chat.
        val listed = target.snapshot(listOf("new"))
        assertEquals(1, listed.size)
        assertEquals("res/strings.xml", listed.single().version.path)
        assertTrue(listed.single().version.reason.isNotBlank())
    }
}
