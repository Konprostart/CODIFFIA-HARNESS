package com.androidharness.app.data.backup

import com.androidharness.app.tools.SecretRedactor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The redaction that keeps a token out of a project archive.
 *
 * A remote URL written as `https://ghp_xxx@github.com/o/r` carries no colon, so the
 * user:password rule misses it; this pins the rule that catches it, and pins that the
 * redacted copy is still usable as a git config.
 */
class GitConfigRedactionTest {

    /** Built from parts so no literal key-shaped string sits in the test source. */
    private fun token() = "ghp_" + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8"

    @Test
    fun `a token-only remote url is redacted`() {
        val config = "[remote \"origin\"]\n\turl = https://${token()}@github.com/o/r.git\n"
        val cleaned = SecretRedactor.redact(config)
        assertFalse("the token must be gone", cleaned.contains(token()))
        assertTrue("the host must survive", cleaned.contains("github.com/o/r.git"))
        assertTrue(cleaned.contains("[redacted]@"))
    }

    @Test
    fun `a user and password remote url is still redacted`() {
        val config = "[remote \"origin\"]\n\turl = https://someone:hunter2secret@github.com/o/r.git\n"
        val cleaned = SecretRedactor.redact(config)
        assertFalse(cleaned.contains("hunter2secret"))
        assertTrue(cleaned.contains("github.com/o/r.git"))
    }

    @Test
    fun `a clean remote url is left exactly as it was`() {
        val config = "[remote \"origin\"]\n\turl = https://github.com/o/r.git\n"
        assertTrue(SecretRedactor.redact(config) == config)
    }

    @Test
    fun `the redacted config still parses as a remote url`() {
        // What matters is that the remainder is a valid address, not that the token is masked.
        val cleaned = SecretRedactor.redact("url = https://${token()}@github.com/o/r.git")
        val url = cleaned.substringAfter("url = ").trim()
        assertTrue(url.startsWith("https://"))
        assertTrue(url.endsWith("github.com/o/r.git"))
    }

    @Test
    fun `a short word before the at sign is not treated as a token`() {
        // Git does not put a bare short username in a URL without a password, and masking
        // ordinary text would corrupt unrelated config.
        val config = "url = https://me@github.com/o/r.git"
        assertTrue(SecretRedactor.redact(config).contains("me@github.com"))
    }
}
