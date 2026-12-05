package com.androidharness.app.data.backup

import com.androidharness.app.data.BackupSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * What the export writes and what a restore reads back, for the two optional parts.
 *
 * The archive is produced directly here rather than through the manager, because the
 * manager needs a Context; the entry shapes and the skip rules are what these pin.
 */
class ProjectBackupOptionalContentTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun chat(id: String) = BackupSession(id = id, title = "Chat $id", createdAt = 1, updatedAt = 2)

    private class Collector : com.androidharness.app.data.ChatBackupArchive.Visitor {
        val chats = mutableListOf<String>()
        val raw = mutableListOf<String>()
        override suspend fun chat(session: BackupSession) { chats += session.id }
        override suspend fun rawEntry(name: String, input: java.io.InputStream) { raw += name }
    }

    private fun read(bytes: ByteArray): Collector {
        val collector = Collector()
        runBlocking { com.androidharness.app.data.ChatBackupArchive.read(ByteArrayInputStream(bytes), collector) }
        return collector
    }

    @Test
    fun `chats included are the ones written`() {
        val buffer = ByteArrayOutputStream()
        com.androidharness.app.data.ChatBackupArchive.Writer(buffer).use { writer ->
            writer.manifest(com.androidharness.app.data.BackupManifest())
            for (id in listOf("this-project-a", "this-project-b")) writer.chat(chat(id))
        }
        assertEquals(listOf("this-project-a", "this-project-b"), read(buffer.toByteArray()).chats)
    }

    @Test
    fun `an archive without chats reads back no chats`() {
        val buffer = ByteArrayOutputStream()
        com.androidharness.app.data.ChatBackupArchive.Writer(buffer).use { writer ->
            writer.manifest(com.androidharness.app.data.BackupManifest())
        }
        assertTrue(read(buffer.toByteArray()).chats.isEmpty())
    }

    @Test
    fun `checkpoint entries are separate from project files and chats`() {
        val buffer = ByteArrayOutputStream()
        com.androidharness.app.data.ChatBackupArchive.Writer(buffer).use { writer ->
            writer.manifest(com.androidharness.app.data.BackupManifest())
            writer.raw("project/checkpoints/session-a/v1.json", "{}".toByteArray())
            writer.raw("project/checkpoints/session-a/v1.gz", byteArrayOf(1, 2, 3))
            writer.chat(chat("session-a"))
        }
        val collected = read(buffer.toByteArray())
        assertEquals(listOf("project/checkpoints/session-a/v1.json", "project/checkpoints/session-a/v1.gz"), collected.raw)
        assertEquals(listOf("session-a"), collected.chats)
    }

    @Test
    fun `a traversal inside a checkpoint name is refused by the writer`() {
        val buffer = ByteArrayOutputStream()
        var threw = false
        try {
            com.androidharness.app.data.ChatBackupArchive.Writer(buffer).use { writer ->
                writer.raw("../escape.json", "{}".toByteArray())
            }
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }
}
