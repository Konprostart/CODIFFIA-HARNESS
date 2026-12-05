package com.androidharness.app.data.backup

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * SHA-256 for archive entries, computed while the bytes stream past.
 *
 * A project archive is far too large to hold in memory, so nothing here ever builds a byte
 * array of content: the caller writes through the returned stream and reads the digest
 * afterwards, or hashes an incoming stream and compares. The digest of `manifest.json` is
 * stored as its own entry so a changed file list is detectable before any content is read.
 */
object ArchiveIntegrity {

    /** The entry that carries the hash of `manifest.json`. */
    const val MANIFEST_HASH_ENTRY = "manifest.sha256"

    /** Streams [out] and exposes the hex digest once the caller closes it. */
    class HashingOutput(private val out: OutputStream) : OutputStream() {
        private val digest = MessageDigest.getInstance("SHA-256")
        private var finished = false

        override fun write(b: Int) {
            digest.update(b.toByte())
            out.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            digest.update(b, off, len)
            out.write(b, off, len)
        }

        override fun flush() = out.flush()

        override fun close() = out.close()

        /** Hex digest of everything written so far. Safe to call once. */
        fun hex(): String {
            check(!finished) { "Digest already taken." }
            finished = true
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    /** Hashes a stream without keeping it. The caller closes both streams. */
    fun hash(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun hash(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Hashes a file on disk, for the post-restore check. */
    fun hash(file: File): String = file.inputStream().use { hash(it) }

    fun matches(expected: String, actual: String): Boolean =
        expected.isNotBlank() && expected.equals(actual, ignoreCase = true)

    /** A short, human-readable form for messages; never the full digest in a warning. */
    fun short(hex: String): String = if (hex.length > 12) hex.take(12) + "…" else hex
}
