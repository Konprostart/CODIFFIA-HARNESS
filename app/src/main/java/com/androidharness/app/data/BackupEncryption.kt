package com.androidharness.app.data

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object BackupEncryption {
    const val MIN_PASSWORD_LENGTH = 6
    const val MAX_PASSWORD_LENGTH = 1024
    const val MAX_BYTES = 4 * 1024 * 1024
    private const val ITERATIONS = 600_000
    private val magic = byteArrayOf(72, 65, 72, 66, 1)
    private const val HEADER_SIZE = 33

    fun encrypt(plain: ByteArray, password: CharArray): ByteArray {
        require(password.size in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH) { "Use a password between $MIN_PASSWORD_LENGTH and $MAX_PASSWORD_LENGTH characters." }
        require(plain.size <= MAX_BYTES - HEADER_SIZE - 16) { "Backup is too large." }
        val random = SecureRandom()
        val salt = ByteArray(16).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val header = magic + salt + nonce
        return header + crypt(Cipher.ENCRYPT_MODE, plain, password, header)
    }

    fun decrypt(file: ByteArray, password: CharArray): ByteArray {
        require(file.size in (HEADER_SIZE + 16)..MAX_BYTES) { "Invalid backup size." }
        require(file.copyOfRange(0, magic.size).contentEquals(magic)) { "Unsupported settings backup." }
        require(password.size in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH) { "Incorrect password or damaged backup." }
        return try {
            crypt(Cipher.DECRYPT_MODE, file.copyOfRange(HEADER_SIZE, file.size), password, file.copyOfRange(0, HEADER_SIZE))
        } catch (_: java.security.GeneralSecurityException) {
            throw IllegalArgumentException("Incorrect password or damaged backup.")
        }
    }

    /**
     * Streaming encryption for a payload of unknown size.
     *
     * Same envelope as the array form: magic, salt, nonce, then AES-GCM ciphertext. Nothing
     * is buffered, so a project archive is written as it is read and MAX_BYTES does not apply.
     */
    fun encryptStream(
        output: java.io.OutputStream,
        password: CharArray,
        body: (java.io.OutputStream) -> Unit,
    ): Long {
        require(password.size in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH) {
            "Use a password between $MIN_PASSWORD_LENGTH and $MAX_PASSWORD_LENGTH characters."
        }
        val random = SecureRandom()
        val salt = ByteArray(16).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val header = magic + salt + nonce
        output.write(header)
        val key = keyFor(password, header)
        val counted = CountingOutput()
        try {
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, header.copyOfRange(21, 33)),
            )
            cipher.updateAAD(header)
            val encrypted = javax.crypto.CipherOutputStream(output, cipher)
            counted.target = encrypted
            val sink = java.io.BufferedOutputStream(counted, 64 * 1024)
            // On failure the streams are abandoned, not closed: closing a GCM cipher finalises
            // it and would append a valid tag to a partial payload, making a broken archive
            // look readable.
            var ok = false
            try {
                body(sink)
                sink.close()
                ok = true
            } finally {
                if (!ok) runCatching { sink.flush() }
            }
            return counted.written
        } finally {
            key.fill(0)
        }
    }

    /** Reads a stream written by [encryptStream]; the ciphertext is decrypted as it arrives. */
    fun decryptStream(
        input: java.io.InputStream,
        password: CharArray,
        body: (java.io.InputStream) -> Unit,
    ) {
        val header = ByteArray(HEADER_SIZE)
        var read = 0
        while (read < HEADER_SIZE) {
            val n = input.read(header, read, HEADER_SIZE - read)
            if (n < 0) throw IllegalArgumentException("Incorrect password or damaged backup.")
            read += n
        }
        require(header.copyOfRange(0, magic.size).contentEquals(magic)) { "Unsupported settings backup." }
        require(password.size in MIN_PASSWORD_LENGTH..MAX_PASSWORD_LENGTH) {
            "Incorrect password or damaged backup."
        }
        val key = keyFor(password, header)
        try {
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                javax.crypto.Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, header.copyOfRange(21, 33)),
            )
            cipher.updateAAD(header)
            try {
                java.io.BufferedInputStream(javax.crypto.CipherInputStream(input, cipher), 64 * 1024).use { plain ->
                    body(plain)
                }
            } catch (e: java.security.GeneralSecurityException) {
                throw IllegalArgumentException("Incorrect password or damaged backup.")
            }
        } finally {
            key.fill(0)
        }
    }

    private fun keyFor(password: CharArray, header: ByteArray): ByteArray {
        val spec = PBEKeySpec(password, header.copyOfRange(5, 21), ITERATIONS, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }

    /** Counts the plaintext the caller writes and forwards it to [target]. */
    private class CountingOutput : java.io.OutputStream() {
        var target: java.io.OutputStream = java.io.OutputStream.nullOutputStream()
        var written = 0L
            private set
        override fun write(b: Int) { target.write(b); written++ }
        override fun write(b: ByteArray, off: Int, len: Int) { target.write(b, off, len); written += len }
        override fun flush() = target.flush()
        override fun close() = target.close()
    }

    private fun crypt(mode: Int, input: ByteArray, password: CharArray, header: ByteArray): ByteArray {
        val spec = PBEKeySpec(password, header.copyOfRange(5, 21), ITERATIONS, 256)
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, header.copyOfRange(21, 33)))
            cipher.updateAAD(header)
            cipher.doFinal(input)
        } finally { key.fill(0) }
    }
}
