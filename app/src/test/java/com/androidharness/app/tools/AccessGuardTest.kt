package com.androidharness.app.tools

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Full access keeps its job — working anywhere on the device — but it no longer
 * opens this app's own private state, the other registered projects, credential
 * folders or the device's block devices.
 */
class AccessGuardTest {

    private fun tmp(): File = guardTmp("access-guard")

    @Test
    fun `path prefix matching is a folder boundary, not a string prefix`() {
        assertTrue(AccessGuard.under("/w/proj/src/a.kt", "/w/proj"))
        assertTrue(AccessGuard.under("/w/proj", "/w/proj"))
        assertFalse(AccessGuard.under("/w/proj2/a.kt", "/w/proj"))
        assertTrue(AccessGuard.under("/anything", "/"))
    }

    @Test
    fun `canonical form resolves dot segments`() {
        val root = tmp()
        Files.createDirectories(File(root, "a/b").toPath())
        assertEquals(File(root, "a").canonicalPath, AccessGuard.canonical("${root.path}/a/b/.."))
    }

    @Test
    fun `private app data is refused in both package names`() {
        // The rule runs on the real device path. A host JVM does not resolve Android's
        // /data/user/N symlink, so a spelling that only exists there proves nothing.
        val onDevice = java.io.File("/data/user/0").isDirectory
        for (path in if (onDevice) listOf(
            "/data/data/com.androidharness.app/files/linux/home",
            "/data/user/0/com.androidharness.app/files/regions.json",
            "/data/user/0/com.codiffia.harness/files/signing.p12",
            "/data/user/0/com.codiffia.harness.debug/files/databases/app.db",
        ) else emptyList()) {
            val denial = AccessGuard.denial(path)
            assertTrue("$path should be private", denial is AccessGuard.Denial.AppPrivate)
        }
        // /data/data is a real directory on both the device and CI, so this half always runs.
        assertTrue(AccessGuard.denial("/data/data/com.codiffia.harness/files/token") is AccessGuard.Denial.AppPrivate)
        assertTrue(AccessGuard.denial("/data/data/com.androidharness.app/files/regions.json") is AccessGuard.Denial.AppPrivate)
    }

    @Test
    fun `another app and ordinary storage stay reachable`() {
        for (path in listOf(
            "/storage/emulated/0/Documents/project/src/main.kt",
            "/data/user/0/com.termux/files/home",
            "/data/local/tmp/build.sh",
            "/system/build.prop",
        )) {
            assertNull(path, AccessGuard.denial(path))
        }
    }

    @Test
    fun `another registered project is refused while the active one is not`() {
        val base = tmp()
        val one = File(base, "project-one").apply { mkdirs() }
        val two = File(base, "project-two").apply { mkdirs() }
        val projects = listOf(
            AccessGuard.Project("One", listOf(one.path)),
            AccessGuard.Project("Two", listOf(two.path)),
        )
        assertNull(AccessGuard.denial(File(two, "a.kt").path, one, projects))
        val denial = AccessGuard.denial(File(one, "a.kt").path, two, projects)
        assertTrue(denial is AccessGuard.Denial.OtherProject)
        assertTrue(denial!!.message.contains("One"))
    }

    @Test
    fun `a sibling with a shared name prefix is a different project`() {
        val base = tmp()
        val one = File(base, "proj").apply { mkdirs() }
        val two = File(base, "proj-notes").apply { mkdirs() }
        val projects = listOf(
            AccessGuard.Project("Main", listOf(one.path)),
            AccessGuard.Project("Notes", listOf(two.path)),
        )
        val denial = AccessGuard.denial(File(one, "x").path, two, projects)
        assertTrue(denial is AccessGuard.Denial.OtherProject)
    }

    @Test
    fun `a symlink to another project is refused by its real target`() {
        val base = tmp()
        val mine = File(base, "mine").apply { mkdirs() }
        val other = File(base, "other").apply { mkdirs() }
        File(other, "secret.txt").writeText("x")
        val link = File(mine, "peek")
        if (!runCatching { Files.createSymbolicLink(link.toPath(), other.toPath()) }.isSuccess) return
        val denial = AccessGuard.denial(File(mine, "peek/secret.txt").path, mine,
            listOf(AccessGuard.Project("Mine", listOf(mine.path)), AccessGuard.Project("Other", listOf(other.path))))
        assertTrue(denial is AccessGuard.Denial.OtherProject)
    }

    @Test
    fun `ssh and signing folders are recognised as credentials`() {
        assertTrue(AccessGuard.isSecretDirectory("/data/user/0/com.termux/files/home/.ssh/id_ed25519"))
        assertTrue(AccessGuard.isSecretDirectory("/data/user/0/com.termux/files/home/.gnupg"))
        assertFalse(AccessGuard.isSecretDirectory("/storage/emulated/0/repo/.ssh-tests/readme.md"))
        assertFalse(AccessGuard.isSecretDirectory("/storage/emulated/0/repo/src/main.kt"))
    }

    @Test
    fun `nested project roots are reported and siblings are not`() {
        val base = tmp()
        val outer = File(base, "outer").apply { mkdirs() }
        val inner = File(outer, "inner").apply { mkdirs() }
        val sibling = File(base, "sibling").apply { mkdirs() }
        val nested = AccessGuard.overlaps(listOf(
            AccessGuard.Project("Outer", listOf(outer.path)),
            AccessGuard.Project("Inner", listOf(inner.path)),
        ))
        assertEquals(1, nested.size)
        assertEquals("Inner", nested.first().first.name)
        val none = AccessGuard.overlaps(listOf(
            AccessGuard.Project("Outer", listOf(outer.path)),
            AccessGuard.Project("Sibling", listOf(sibling.path)),
        ))
        assertTrue(none.isEmpty())
    }

    @Test
    fun `file tool guard resolves the tool context root`() {
        val base = tmp()
        val mine = File(base, "mine").apply { mkdirs() }
        val other = File(base, "other").apply { mkdirs() }
        val ctx = ToolContext(
            workspace = com.androidharness.app.workspace.UnboundedFileFs(mine),
            projects = { listOf(ProjectRoots("Mine", listOf(mine.path)), ProjectRoots("Other", listOf(other.path))) },
        )
        assertNull(AccessGuard.forTool(ctx, File(mine, "a.kt").path, File(mine, "a.kt").canonicalPath))
        assertNotNull(AccessGuard.forTool(ctx, File(other, "a.kt").path, File(other, "a.kt").canonicalPath))
        assertNotNull(AccessGuard.forTool(ctx, "/data/user/0/com.codiffia.harness/files/x",
            "/data/user/0/com.codiffia.harness/files/x"))
    }
}
