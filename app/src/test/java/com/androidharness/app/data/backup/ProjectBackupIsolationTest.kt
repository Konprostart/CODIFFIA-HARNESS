package com.androidharness.app.data.backup

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A backup of one project never reads another project's folder. */
class ProjectBackupIsolationTest {

        /** Shared-storage scratch: the app-private temp dir is itself a protected folder. */
    private fun tmp(): File = com.androidharness.app.tools.guardTmp("backup-isolation")

    @Test
    fun `a file inside another project is excluded`() {
        val base = tmp()
        val outer = File(base, "outer").apply { mkdirs() }
        val inner = File(outer, "inner").apply { mkdirs() }
        val file = File(inner, "src.kt").apply { writeText("x") }
        // A nested project root is excluded, and so is any root that contains the file.
        assertTrue(ProjectBackupPaths.insideOtherProject(file, listOf(inner.canonicalPath)))
        assertTrue(ProjectBackupPaths.insideOtherProject(file, listOf(outer.canonicalPath)))
        // A sibling whose name merely starts with the same letters is a different folder.
        val sibling = File(base, "outer-notes").apply { mkdirs() }
        assertFalse(ProjectBackupPaths.insideOtherProject(file, listOf(sibling.canonicalPath)))
        assertFalse(ProjectBackupPaths.insideOtherProject(file, emptyList()))
    }

    @Test
    fun `a sibling with a shared name prefix is not another project`() {
        val base = tmp()
        val one = File(base, "proj").apply { mkdirs() }
        val two = File(base, "proj-notes").apply { mkdirs() }
        val file = File(one, "a.kt").apply { writeText("x") }
        assertFalse(ProjectBackupPaths.insideOtherProject(file, listOf(two.canonicalPath)))
    }

    @Test
    fun `a symlink into another project is excluded by its target`() {
        val base = tmp()
        val mine = File(base, "mine").apply { mkdirs() }
        val other = File(base, "other").apply { mkdirs() }
        val target = File(other, "secret.txt").apply { writeText("x") }
        val link = File(mine, "peek")
        if (!runCatching { Files.createSymbolicLink(link.toPath(), other.toPath()) }.isSuccess) return
        assertTrue(ProjectBackupPaths.insideOtherProject(File(link, "secret.txt"), listOf(other.canonicalPath)))
        assertTrue(target.exists())
    }

    @Test
    fun `the project's own files stay included`() {
        val base = tmp()
        val mine = File(base, "mine").apply { mkdirs() }
        val other = File(base, "other").apply { mkdirs() }
        val file = File(mine, "src/a.kt").apply { parentFile.mkdirs(); writeText("x") }
        assertFalse(ProjectBackupPaths.insideOtherProject(file, listOf(other.canonicalPath)))
        assertTrue(ProjectBackupPaths.inside(mine, file))
    }
}
