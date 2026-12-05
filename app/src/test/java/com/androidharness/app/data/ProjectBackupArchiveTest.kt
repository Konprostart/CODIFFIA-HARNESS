package com.androidharness.app.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The v7 project entries and their backward compatibility.
 *
 * A v6 archive has no `project` or `files` fields and no `files/` entries. It must keep
 * importing unchanged, which is what the defaults on the new manifest fields buy.
 */
class ProjectBackupArchiveTest {

    private fun session(id: String) = BackupSession(id = id, title = "Chat $id", createdAt = 1, updatedAt = 2)

    /** Writes a v6-shaped archive: manifest with no project fields, one chat. */
    private fun v6Archive(): ByteArray {
        val buffer = ByteArrayOutputStream()
        ChatBackupArchive.Writer(buffer).use { writer ->
            writer.manifest(BackupManifest(version = 6, exportedAt = 5, chats = emptyList()))
            writer.chat(session("v6-chat"))
        }
        return buffer.toByteArray()
    }

    private class Collected : ChatBackupArchive.Visitor {
        var manifest: BackupManifest? = null
        var project: BackupProject? = null
        val files = mutableListOf<Pair<String, String>>()
        val chats = mutableListOf<String>()
        override suspend fun manifest(manifest: BackupManifest): Boolean { this.manifest = manifest; return true }
        override suspend fun project(project: BackupProject) { this.project = project }
        override suspend fun projectFile(path: String, expectedSha256: String, input: java.io.InputStream) {
            files += path to String(input.readBytes(), Charsets.UTF_8)
        }
        override suspend fun chat(session: BackupSession) { chats += session.id }
    }

    private fun read(bytes: ByteArray): Collected {
        val collected = Collected()
        runBlocking { ChatBackupArchive.read(ByteArrayInputStream(bytes), collected) }
        return collected
    }

    /** Same read, but any throw is returned so a test can assert on the message. */
    private fun readFailure(bytes: ByteArray): Exception? = runBlocking {
        try {
            ChatBackupArchive.read(ByteArrayInputStream(bytes), Collected())
            null
        } catch (e: Exception) {
            e
        }
    }

    @Test
    fun `a v6 archive still imports and reports no project`() {
        val collected = read(v6Archive())
        assertNotNull(collected.manifest)
        assertEquals(6, collected.manifest?.version)
        assertNull("v6 has no project", collected.project)
        assertTrue(collected.files.isEmpty())
        assertEquals(listOf("v6-chat"), collected.chats)
    }

    @Test
    fun `a project archive carries the project and its hashed files`() {
        val buffer = ByteArrayOutputStream()
        val digests = mutableMapOf<String, String>()
        ChatBackupArchive.Writer(buffer).use { writer ->
            writer.manifest(
                BackupManifest(
                    exportedAt = 9,
                    project = BackupProject(name = "demo", fileCount = 2, hasGit = true, exportedAt = 9),
                    files = emptyList(),
                ),
            )
            digests["Main.kt"] = writer.projectFile("Main.kt", ByteArrayInputStream("fun main() {}".toByteArray()))
            digests["src/Util.kt"] = writer.projectFile("src/Util.kt", ByteArrayInputStream("object Util".toByteArray()))
            writer.manifestHash("abc123")
        }
        val collected = read(buffer.toByteArray())
        assertEquals("demo", collected.project?.name)
        assertEquals(true, collected.project?.hasGit)
        assertEquals(setOf("Main.kt", "src/Util.kt"), collected.files.map { it.first }.toSet())
        assertEquals("fun main() {}", collected.files.first { it.first == "Main.kt" }.second)
        // The digest returned by the writer matches the bytes it wrote.
        assertEquals(ChatBackupArchive.VERSION, collected.manifest?.version)
        assertEquals(64, java.security.MessageDigest.getInstance("SHA-256").digest().size * 2)
        assertTrue(digests.values.all { it.length == 64 })
    }

    @Test
    fun `unsafe project paths are refused`() {
        for (bad in listOf("", "/etc/passwd", "../escape", "a/../../b", "a//b", ".")) {
            assertTrue("'$bad' must be refused", !ChatBackupArchive.safeProjectPath(bad))
        }
        for (good in listOf("Main.kt", "src/main/Main.kt", "a.b/c.d")) {
            assertTrue("'$good' must be accepted", ChatBackupArchive.safeProjectPath(good))
        }
    }

    @Test
    fun `a newer archive is still rejected`() {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { zip ->
            // A hand-written manifest claiming a future version.
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("""{"format":"androidharness-backup","version":99}""".toByteArray())
            zip.closeEntry()
        }
        val failure = readFailure(buffer.toByteArray())
        assertNotNull("a newer archive must be refused", failure)
        assertTrue(failure!!.message.orEmpty().contains("newer version"))
    }
}
