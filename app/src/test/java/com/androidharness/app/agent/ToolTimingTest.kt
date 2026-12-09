package com.androidharness.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How a finished tool call is classified for the timing table.
 *
 * The point of the row is to separate the calls that dominate wall time (builds, downloads)
 * from the many cheap ones, and to never carry anything a command contained.
 */
class ToolTimingTest {

    @Test
    fun `a gradle build is classified as a build`() {
        assertEquals("build", ToolTiming.operation("shell", "./gradlew assembleDebug"))
        assertEquals("build", ToolTiming.operation("shell", "cd app && ./gradlew :app:assembleRelease"))
        assertEquals("build", ToolTiming.operation("shell", "gradlew bundleRelease"))
    }

    @Test
    fun `fetching bytes is classified as a download`() {
        assertEquals("download", ToolTiming.operation("shell", "curl -sL https://example.com/a.apk -o a.apk"))
        assertEquals("download", ToolTiming.operation("shell", "wget https://example.com/x.zip"))
        assertEquals("download", ToolTiming.operation("http_request", null))
    }

    @Test
    fun `an ordinary command stays a plain shell call`() {
        assertEquals("shell", ToolTiming.operation("shell", "ls -la"))
        assertEquals("shell", ToolTiming.operation("shell", "git status"))
        assertEquals("read", ToolTiming.operation("read_file", null))
        assertEquals("background", ToolTiming.operation("shell_background", "./gradlew assembleDebug"))
    }

    @Test
    fun `build and download detection do not fire on unrelated text`() {
        // A grep over the sources is a search, not a build: it never invokes Gradle.
        assertFalse(ToolTiming.isBuild("grep -rn 'compileSdk' app/src"))
        // Reading a file that mentions a downloader is not a download.
        assertFalse(ToolTiming.isDownload("cat README.md"))
        assertFalse(ToolTiming.isDownload("ls -la download"))
        // A command that does run the build does match, even with a wrapper in front of it.
        assertTrue(ToolTiming.isBuild("bash ./gradlew assembleDebug --no-daemon"))
    }

    @Test
    fun `a row keeps the facts and nothing else`() {
        val row = ToolTiming.row(
            sessionId = "s1",
            toolName = "shell",
            command = "curl -H 'Authorization: Bearer SECRET' https://example.com/a.apk -o a.apk",
            durationMs = 1234,
            ok = true,
            now = 99L,
        )
        assertEquals("s1", row.sessionId)
        assertEquals("shell", row.toolName)
        assertEquals(1234L, row.durationMs)
        assertEquals("download", row.operation)
        assertTrue(row.ok)
        assertEquals(99L, row.createdAt)
        // The command itself must never reach the row: only its classification does.
        assertFalse(row.toString().contains("SECRET"))
        assertFalse(row.toString().contains("example.com"))
    }

    @Test
    fun `a negative duration is clamped instead of stored`() {
        val row = ToolTiming.row("s", "shell", null, durationMs = -5, ok = false)
        assertEquals(0L, row.durationMs)
    }
}
