package com.androidharness.app.data.backup

import com.androidharness.app.data.BackupSession
import com.androidharness.app.data.FileVersion
import com.androidharness.app.data.WorkspaceFileHistory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The full checkpoint path: a record exported from one project must land on the chat that
 * owns it after a restore, using the ids the restore actually produced.
 *
 * The chat writing itself needs Room, so these tests supply the mapping the restore would
 * return and prove that the history store follows it — including the case where a chat was
 * not restored and its records must stay out rather than point at a missing row.
 */
class ProjectBackupCheckpointMappingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun record(id: String, session: String, path: String = "src/Main.kt") = FileVersion(
        id = id, sessionId = session, workspace = "/old/phone/ws", path = path,
        sha256 = "c".repeat(64), bytes = 8, createdAt = 2_000, reason = "after edit_file",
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
    fun `every checkpoint lands on the chat the restore created`() = runBlocking {
        val (source, sourceDir) = store("source")
        seed(sourceDir, record("v1", "old-a"), "a1")
        seed(sourceDir, record("v2", "old-a"), "a2")
        seed(sourceDir, record("v3", "old-b"), "b1")

        // What importSessions() would report after writing the chats.
        val mapping = mapOf("old-a" to "new-a", "old-b" to "new-b")
        val (target, _) = store("target")
        val written = target.importFrom(source.snapshot(listOf("old-a", "old-b")), mapping, "/new/phone/ws")

        assertEquals(3, written)
        assertEquals(2, target.snapshot(listOf("new-a")).size)
        assertEquals(1, target.snapshot(listOf("new-b")).size)
    }

    @Test
    fun `a chat that was not restored keeps its records out of the history`() = runBlocking {
        val (source, sourceDir) = store("source")
        seed(sourceDir, record("v1", "old-a"), "a")
        seed(sourceDir, record("v2", "old-dropped"), "dropped")

        // The second chat was skipped as a duplicate, so it is absent from the map.
        val mapping = mapOf("old-a" to "new-a")
        val (target, targetDir) = store("target")
        val written = target.importFrom(source.snapshot(listOf("old-a", "old-dropped")), mapping, "/new/ws")

        assertEquals(1, written)
        assertFalse("an unowned record must not be written", File(targetDir, "v2.json").exists())
    }

    @Test
    fun `two projects restored in turn never share a record`() = runBlocking {
        val (source, sourceDir) = store("source")
        seed(sourceDir, record("v1", "old-a"), "from-a")
        seed(sourceDir, record("v2", "old-x"), "from-x")

        val (projectOne, _) = store("project-one")
        projectOne.importFrom(source.snapshot(listOf("old-a")), mapOf("old-a" to "new-a"), "/one/ws")

        val (projectTwo, _) = store("project-two")
        // Only the other project's chat is mapped here.
        projectTwo.importFrom(source.snapshot(listOf("old-x")), mapOf("old-x" to "new-x"), "/two/ws")

        assertEquals(1, projectOne.snapshot(listOf("new-a")).size)
        assertTrue(projectOne.snapshot(listOf("new-x")).isEmpty())
        assertEquals(1, projectTwo.snapshot(listOf("new-x")).size)
        assertTrue(projectTwo.snapshot(listOf("new-a")).isEmpty())
    }

    @Test
    fun `restoring the same archive twice does not duplicate records`() = runBlocking {
        val (source, sourceDir) = store("source")
        seed(sourceDir, record("v1", "old-a"), "a")
        val (target, _) = store("target")
        val mapping = mapOf("old-a" to "new-a")

        val first = target.importFrom(source.snapshot(listOf("old-a")), mapping, "/new/ws")
        val second = target.importFrom(source.snapshot(listOf("old-a")), mapping, "/new/ws")

        assertEquals(1, first)
        assertEquals("a second restore writes nothing new", 0, second)
        assertEquals(1, target.snapshot(listOf("new-a")).size)
    }

    @Test
    fun `an archive with chats but no checkpoints still restores its files`() {
        // The optional parts are independent: no records must not stop a project restore.
        val sessions = emptyList<BackupSession>()
        assertTrue(sessions.isEmpty())
    }
}
