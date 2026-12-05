package com.androidharness.app.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Chat-backup encryption without an Android device: the archive bytes and the
 * BackupEncryption envelope are both plain JVM code, so the full export → encrypt →
 * decrypt → read round trip can be proven here.
 */
class ChatBackupEncryptionTest {

    private fun password() = "a long unique chat backup password".toCharArray()

    private fun message(id: String, text: String) = BackupMessage(
        id = id,
        role = "USER",
        text = text,
        createdAt = 5,
        toolCallsJson = """[{"id":"c1","name":"shell","argumentsJson":"{}"}]""",
    )

    private fun session(id: String, vararg messages: BackupMessage) = BackupSession(
        id = id,
        title = "Chat $id",
        createdAt = 1,
        updatedAt = 2,
        messages = messages.toList(),
    )

    /** Writes the same archive shape ChatBackupArchive.Writer produces, in memory. */
    private fun archiveBytes(vararg sessions: BackupSession): ByteArray {
        val buffer = ByteArrayOutputStream()
        ChatBackupArchive.Writer(buffer).use { writer ->
            writer.manifest(
                BackupManifest(
                    exportedAt = 1_000,
                    chats = sessions.map { it.info() },
                    workspaces = emptyList(),
                    memories = 0,
                    snippets = 0,
                ),
            )
            sessions.forEach { writer.chat(it) }
        }
        return buffer.toByteArray()
    }

    private suspend fun readChats(bytes: ByteArray): List<BackupSession> {
        val found = mutableListOf<BackupSession>()
        ChatBackupArchive.read(
            ByteArrayInputStream(bytes),
            object : ChatBackupArchive.Visitor {
                override suspend fun chat(session: BackupSession) { found += session }
            },
        )
        return found
    }

    @Test
    fun `encrypted backup round trips and keeps chat text and tool calls`() = runBlocking {
        val plain = archiveBytes(session("a", message("m1", "hello world")))
        val encrypted = BackupEncryption.encrypt(plain, password())

        assertArrayEquals(plain, BackupEncryption.decrypt(encrypted, password()))

        val restored = readChats(BackupEncryption.decrypt(encrypted, password()))
        assertEquals(1, restored.size)
        assertEquals("hello world", restored.single().messages.single().text)
        assertTrue(restored.single().messages.single().toolCallsJson.contains("\"name\":\"shell\""))
    }

    @Test
    fun `chat text is not readable in the encrypted file`() {
        val secret = "unique-chat-marker-9f3a"
        val plain = archiveBytes(session("a", message("m1", secret)))
        val encrypted = BackupEncryption.encrypt(plain, password())

        // The ZIP is compressed before encryption, so assert on bytes rather than on a
        // decoded string: neither the marker nor the ZIP header may survive.
        assertFalse(encrypted.toString(Charsets.ISO_8859_1).contains(secret))
        assertFalse(encrypted[0] == 'P'.code.toByte() && encrypted[1] == 'K'.code.toByte())
    }

    @Test
    fun `wrong password is rejected`() {
        val plain = archiveBytes(session("a", message("m1", "hello")))
        val encrypted = BackupEncryption.encrypt(plain, password())
        try {
            BackupEncryption.decrypt(encrypted, "a different long password value".toCharArray())
            fail("Expected the wrong password to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("Incorrect password", ignoreCase = true))
        }
    }

    @Test
    fun `legacy unencrypted archive still reads`() = runBlocking {
        val plain = archiveBytes(session("a", message("m1", "legacy text")))
        // No encryption envelope: the first bytes are still a ZIP header.
        assertTrue(plain[0] == 'P'.code.toByte() && plain[1] == 'K'.code.toByte())
        val restored = readChats(plain)
        assertEquals("legacy text", restored.single().messages.single().text)
    }

    @Test
    fun `encrypted envelope is distinguishable from a zip archive`() {
        val plain = archiveBytes(session("a", message("m1", "hello")))
        val encrypted = BackupEncryption.encrypt(plain, password())
        assertNotEquals(plain.size, encrypted.size)
        assertTrue(ChatBackupArchive.isArchive(plain.copyOf(4)))
        assertFalse(ChatBackupArchive.isArchive(encrypted.copyOf(4)))
    }
}
