package com.androidharness.app.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Exporting and re-importing checkpoint records.
 *
 * A restored project lives somewhere else and its chats are new rows, so the records must
 * follow: the version id stays (that is what `restore` looks up), while `sessionId` and the
 * workspace path are rewritten. Nothing here touches a real workspace.
 */
class WorkspaceFileHistoryExportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun version(id: String, session: String, path: String = "src/Main.kt") = FileVersion(
        id = id,
        sessionId = session,
        workspace = "/old/phone/workspace",
        path = path,
        sha256 = "a".repeat(64),
        bytes = 12,
        createdAt = 1_000,
        reason = "after edit_file",
    )

    private fun history(name: String = "history"): Pair<WorkspaceFileHistory, File> {
        val dir = File(tmp.root, name).apply { mkdirs() }
        return WorkspaceFileHistory(dir) to dir
    }

    private fun seed(dir: File, record: FileVersion, content: String) {
        dir.resolve("${record.id}.json").writeText(
            kotlinx.serialization.json.Json { encodeDefaults = true }
                .encodeToString(FileVersion.serializer(), record),
        )
        dir.resolve("${record.id}.gz").writeBytes(content.toByteArray())
    }

    @Test
    fun `a snapshot returns only the requested sessions with their payloads`() = runBlocking {
        val (store, dir) = history()
        val mine = version("v1", "session-a")
        val other = version("v2", "session-b")
        seed(dir, mine, "content-a")
        seed(dir, other, "content-b")

        val snapshots = store.snapshot(listOf("session-a"))
        assertEquals(1, snapshots.size)
        assertEquals("v1", snapshots.single().version.id)
        assertEquals("content-a", String(snapshots.single().payload!!))
    }

    @Test
    fun `a snapshot of an unknown session is empty rather than failing`() = runBlocking {
        val (store, _) = history()
        assertTrue(store.snapshot(listOf("nothing")).isEmpty())
    }

    @Test
    fun `import rewrites the session and the workspace but keeps the version id`() = runBlocking {
        val (source, sourceDir) = history("source")
        val record = version("v1", "old-session")
        seed(sourceDir, record, "payload")

        val (target, targetDir) = history("target")
        val written = target.importFrom(source.snapshot(listOf("old-session")), mapOf("old-session" to "new-session"), "/new/phone/workspace")
        assertEquals(1, written)

        val stored = targetDir.resolve("v1.json").readText()
        assertTrue("session rewritten", stored.contains("\"new-session\""))
        assertTrue("workspace rewritten", stored.contains("/new/phone/workspace"))
        assertTrue("id kept", stored.contains("\"v1\""))
        assertTrue("payload kept", File(targetDir, "v1.gz").readText() == "payload")
    }

    @Test
    fun `an imported record is found again by its session`() = runBlocking {
        val (source, sourceDir) = history("source")
        seed(sourceDir, version("v1", "old-session", "res/strings.xml"), "x")
        val (target, _) = history("target")
        target.importFrom(source.snapshot(listOf("old-session")), mapOf("old-session" to "new-session"), "/new/ws")

        val again = target.snapshot(listOf("new-session"))
        assertEquals(1, again.size)
        assertEquals("res/strings.xml", again.single().version.path)
        assertEquals("/new/ws", again.single().version.workspace)
    }

    @Test
    fun `a record without its payload is skipped instead of written half`() = runBlocking {
        val (source, sourceDir) = history("source")
        val record = version("v1", "old-session")
        // Only the metadata exists; there is nothing to restore for it.
        sourceDir.resolve("v1.json").writeText(
            kotlinx.serialization.json.Json { encodeDefaults = true }
                .encodeToString(FileVersion.serializer(), record),
        )
        val (target, targetDir) = history("target")
        val written = target.importFrom(source.snapshot(listOf("old-session")), mapOf("old-session" to "new-session"), "/new/ws")
        assertEquals(0, written)
        assertTrue(!File(targetDir, "v1.json").exists())
    }
}
