package com.androidharness.app.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * The streaming envelope: a payload of unknown size is encrypted as it is written and read
 * back in one pass, and the format is the same one the array helpers produce.
 */
class BackupEncryptionStreamTest {

    private fun password() = "a long unique project backup pass".toCharArray()

    private fun payload(size: Int) = ByteArray(size) { (it % 251).toByte() }

    @Test
    fun `a streamed payload round trips unchanged`() {
        val data = payload(300_000)
        val output = ByteArrayOutputStream()
        val written = BackupEncryption.encryptStream(output, password()) { sink -> sink.write(data) }
        assertEquals(data.size.toLong(), written)

        val recovered = ByteArrayOutputStream()
        BackupEncryption.decryptStream(ByteArrayInputStream(output.toByteArray()), password()) { plain -> plain.copyTo(recovered) }
        assertArrayEquals(data, recovered.toByteArray())
    }

    @Test
    fun `an empty payload still produces the header and round trips`() {
        val output = ByteArrayOutputStream()
        BackupEncryption.encryptStream(output, password()) { }
        assertTrue("header is written even with no body", output.size() > 33)
        val recovered = ByteArrayOutputStream()
        BackupEncryption.decryptStream(ByteArrayInputStream(output.toByteArray()), password()) { it.copyTo(recovered) }
        assertEquals(0, recovered.size())
    }

    @Test
    fun `a streamed archive is readable by the array decrypt`() {
        // The two paths share one envelope, so a file written by either can be read by both.
        val data = payload(5_000)
        val output = ByteArrayOutputStream()
        BackupEncryption.encryptStream(output, password()) { it.write(data) }
        val bytes = output.toByteArray()
        assertArrayEquals(data, BackupEncryption.decrypt(bytes, password()))
    }

    @Test
    fun `the wrong password fails while reading the stream`() {
        val output = ByteArrayOutputStream()
        BackupEncryption.encryptStream(output, password()) { it.write(payload(1_000)) }
        var threw = false
        try {
            BackupEncryption.decryptStream(
                ByteArrayInputStream(output.toByteArray()),
                "a completely different passphrase".toCharArray(),
            ) { it.readBytes() }
        } catch (e: Exception) {
            threw = true
        }
        assertTrue("a wrong password must not yield data", threw)
    }

    @Test
    fun `a truncated stream is refused instead of returning partial data`() {
        val output = ByteArrayOutputStream()
        BackupEncryption.encryptStream(output, password()) { it.write(payload(2_000)) }
        val cut = output.toByteArray().copyOf(output.size() - 8)
        var threw = false
        try {
            BackupEncryption.decryptStream(ByteArrayInputStream(cut), password()) { it.readBytes() }
        } catch (e: Exception) {
            threw = true
        }
        assertTrue("damaged ciphertext must not be accepted", threw)
    }

    @Test
    fun `a short password is refused before any bytes are written`() {
        val output = ByteArrayOutputStream()
        var threw = false
        try {
            BackupEncryption.encryptStream(output, "short".toCharArray()) { it.write(byteArrayOf(1)) }
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals("nothing may be written on a refused password", 0, output.size())
    }

    @Test
    fun `a body that throws leaves no usable archive`() {
        val output = ByteArrayOutputStream()
        var threw = false
        try {
            BackupEncryption.encryptStream(output, password()) { sink ->
                sink.write(byteArrayOf(1, 2, 3))
                throw IllegalStateException("disk full")
            }
        } catch (e: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        // Whatever landed cannot be decrypted into a complete payload.
        var readable = false
        try {
            BackupEncryption.decryptStream(ByteArrayInputStream(output.toByteArray()), password()) { plain ->
                plain.readBytes()
                readable = true
            }
        } catch (e: Exception) {
            readable = false
        }
        assertFalse("a half-written stream must not decrypt cleanly", readable)
    }
}
