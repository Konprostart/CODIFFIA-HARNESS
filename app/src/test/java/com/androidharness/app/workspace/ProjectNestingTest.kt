package com.androidharness.app.workspace

import com.androidharness.app.data.db.ProjectEntity
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Two projects may sit side by side, never one inside the other: a backup or a
 * walk of the outer one would read the inner one.
 */
class ProjectNestingTest {

        /** Shared-storage scratch: the app-private temp dir is itself a protected folder. */
    private fun tmp(): File {
        val base = File("/storage/emulated/0/Android/data/com.androidharness.app/files/.harness-test")
        return runCatching { base.mkdirs(); Files.createTempDirectory(base.toPath(), "guard").toFile() }
            .getOrElse { Files.createTempDirectory("guard").toFile() }
    }

    private fun project(id: String, path: String) =
        ProjectEntity(id = id, name = id, kind = WorkspaceManager.KIND_SHELL, uri = path, lastUsedAt = 0)

    @Test
    fun `a project inside another is refused`() {
        val base = tmp()
        val outer = File(base, "outer").apply { mkdirs() }
        val inner = File(outer, "inner").apply { mkdirs() }
        val reason = WorkspaceManager.nestingConflict(listOf(project("Outer", outer.path)), inner.path)
        assertNotNull(reason)
    }

    @Test
    fun `adding a parent above an existing project is refused`() {
        val base = tmp()
        val outer = File(base, "outer").apply { mkdirs() }
        val inner = File(outer, "inner").apply { mkdirs() }
        val reason = WorkspaceManager.nestingConflict(listOf(project("Inner", inner.path)), outer.path)
        assertNotNull(reason)
    }

    @Test
    fun `siblings and a shared name prefix are fine`() {
        val base = tmp()
        val one = File(base, "proj").apply { mkdirs() }
        val two = File(base, "proj-notes").apply { mkdirs() }
        val three = File(base, "other").apply { mkdirs() }
        assertNull(WorkspaceManager.nestingConflict(listOf(project("One", one.path)), two.path))
        assertNull(WorkspaceManager.nestingConflict(listOf(project("One", one.path)), three.path))
    }

    @Test
    fun `the same folder is handled by dedupe, not by the nesting rule`() {
        val base = tmp()
        val dir = File(base, "same").apply { mkdirs() }
        assertNull(WorkspaceManager.nestingConflict(listOf(project("Same", dir.path)), dir.path))
    }

    @Test
    fun `dot segments do not hide a nesting`() {
        val base = tmp()
        val outer = File(base, "outer").apply { mkdirs() }
        File(outer, "inner").apply { mkdirs() }
        val sneaky = File(outer, "inner").path + "/../inner"
        assertNotNull(WorkspaceManager.nestingConflict(listOf(project("Outer", outer.path)), sneaky))
    }

    @Test
    fun `a symlinked path to an existing project is refused by its real target`() {
        val base = tmp()
        val real = File(base, "real").apply { mkdirs() }
        val link = File(base, "link")
        if (!runCatching { Files.createSymbolicLink(link.toPath(), real.toPath()) }.isSuccess) return
        assertNotNull(WorkspaceManager.nestingConflict(listOf(project("Real", real.path)), link.path + "/sub"))
    }
}
