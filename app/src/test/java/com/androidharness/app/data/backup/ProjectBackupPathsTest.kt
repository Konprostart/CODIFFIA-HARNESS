package com.androidharness.app.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Containment and deny rules for project export, plus the streaming digest.
 * These are the guarantees that keep one project out of another's archive and keep
 * credentials out of every archive.
 */
class ProjectBackupPathsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun dir(name: String): File = File(tmp.root, name).apply { mkdirs() }

    @Test
    fun `a file inside the project is accepted`() {
        val root = dir("proj")
        val file = File(root, "src/Main.kt").apply { parentFile?.mkdirs(); writeText("x") }
        assertTrue(ProjectBackupPaths.inside(root, file))
    }

    @Test
    fun `a sibling project with a shared prefix is rejected`() {
        // /w/proj and /w/proj2 share a string prefix but not a path prefix.
        val root = dir("proj")
        val other = File(tmp.root, "proj2/secret.txt").apply { parentFile?.mkdirs(); writeText("x") }
        assertFalse(ProjectBackupPaths.inside(root, other))
    }

    @Test
    fun `a traversal above the root is rejected`() {
        val root = dir("proj")
        val escape = File(root, "../outside.txt")
        assertFalse(ProjectBackupPaths.inside(root, escape))
    }

    @Test
    fun `the global gitconfig is outside any project root`() {
        val root = dir("proj")
        val global = File(tmp.root, "home/.gitconfig").apply { parentFile?.mkdirs(); writeText("x") }
        assertFalse(ProjectBackupPaths.inside(root, global))
    }

    @Test
    fun `credential files are denied by name`() {
        for (name in listOf(".env", ".env.production", "local.properties", "keystore.properties", "id_rsa")) {
            assertTrue(name, ProjectBackupPaths.deniedFile(File("/p/$name")))
        }
    }

    @Test
    fun `credential files are denied by extension`() {
        for (name in listOf("release.jks", "upload.keystore", "key.p12", "server.pem", "signing.key")) {
            assertTrue(name, ProjectBackupPaths.deniedFile(File("/p/$name")))
        }
    }

    @Test
    fun `ordinary project files are not denied`() {
        for (name in listOf("Main.kt", "build.gradle.kts", "README.md", ".gitignore", "settings.xml")) {
            assertFalse(name, ProjectBackupPaths.deniedFile(File("/p/$name")))
        }
    }

    @Test
    fun `build output is skipped unless asked for`() {
        assertTrue(ProjectBackupPaths.skippedFolder("app/build/outputs/x.apk", includeBuildOutput = false))
        assertFalse(ProjectBackupPaths.skippedFolder("app/build/outputs/x.apk", includeBuildOutput = true))
    }

    @Test
    fun `dependency folders are always skipped`() {
        for (rel in listOf("node_modules/x/y.js", "vendor/lib/a.c", ".gradle/cache")) {
            assertTrue(rel, ProjectBackupPaths.skippedFolder(rel, includeBuildOutput = true))
        }
    }

    @Test
    fun `source paths are not skipped`() {
        for (rel in listOf("src/main/Main.kt", "app/src/main/AndroidManifest.xml", "build.gradle.kts")) {
            assertFalse(rel, ProjectBackupPaths.skippedFolder(rel, includeBuildOutput = false))
        }
    }
}

/** The digest must be equal for equal bytes and independent of how they arrived. */
class ArchiveIntegrityTest {

    @Test
    fun `the empty digest is the documented sha256 of nothing`() {
        val buffer = ByteArrayOutputStream()
        val hashing = ArchiveIntegrity.HashingOutput(buffer)
        val digest = hashing.hex()
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", digest)
        assertEquals(0, buffer.size())
    }

    @Test
    fun `streamed and buffered hashes agree`() {
        val payload = ByteArray(150_000) { (it % 251).toByte() }
        val expected = ArchiveIntegrity.hash(payload)

        val buffer = ByteArrayOutputStream()
        val hashing = ArchiveIntegrity.HashingOutput(buffer)
        // Deliberately unsplit: several small writes must give the same digest.
        var offset = 0
        while (offset < payload.size) {
            val n = minOf(997, payload.size - offset)
            hashing.write(payload, offset, n)
            offset += n
        }
        assertEquals(expected, hashing.hex())
        assertEquals(payload.size, buffer.size())
    }

    @Test
    fun `a single changed byte changes the digest`() {
        val a = ArchiveIntegrity.hash(ByteArray(1024) { 1 })
        val b = ArchiveIntegrity.hash(ByteArray(1024) { 1 }.also { it[512] = 2 })
        assertFalse(ArchiveIntegrity.matches(a, b))
    }

    @Test
    fun `matching is case insensitive and blank never matches`() {
        val digest = ArchiveIntegrity.hash(byteArrayOf(1, 2, 3))
        assertTrue(ArchiveIntegrity.matches(digest.uppercase(), digest))
        assertFalse(ArchiveIntegrity.matches("", digest))
    }

    @Test
    fun `taking the digest twice is refused`() {
        val hashing = ArchiveIntegrity.HashingOutput(ByteArrayOutputStream())
        hashing.hex()
        var threw = false
        try { hashing.hex() } catch (e: IllegalStateException) { threw = true }
        assertTrue(threw)
    }
}
