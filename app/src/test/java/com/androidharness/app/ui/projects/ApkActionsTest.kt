package com.androidharness.app.ui.projects

import com.androidharness.app.data.db.WorkProjectEntity
import com.androidharness.app.workspace.ChatWorkspaceSelection
import com.androidharness.app.workspace.ChatWorkspaceGrant
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which projects get Build APK, and which APKs each one is shown.
 *
 * Every case is a real temporary folder, because both answers start from the disk: a project
 * is buildable when its folder holds an Android module, and its APKs come from its own store.
 */
class ApkActionsTest {

    private fun dir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    private fun androidProject(): File = dir("android").apply {
        File(this, "app").mkdirs()
        File(File(this, "app"), "build.gradle.kts").writeText("plugins { id(\"com.android.application\") }")
    }

    private fun workProject(id: String, workspaceIds: List<String>): WorkProjectEntity =
        WorkProjectEntity(
            id = id,
            name = "P-$id",
            selectionJson = ChatWorkspaceSelection.encode(
                ChatWorkspaceSelection(workspaceIds.first(), workspaceIds.map { ChatWorkspaceGrant(it, true) }),
            ),
            createdAt = 1L,
        )

    /** An APK whose real bytes are irrelevant: the store only counts and copies files. */
    private fun fakeApk(dir: File, name: String = "app-debug.apk"): File =
        File(dir, name).apply { parentFile.mkdirs(); writeBytes(ByteArray(64) { 1 }) }

    @Test
    fun `a Gradle Android module is buildable`() {
        assertTrue(ApkActions.isAndroidGradleProject(androidProject()))
    }

    @Test
    fun `a groovy build file is buildable too`() {
        val root = dir("groovy")
        File(root, "app").mkdirs()
        File(File(root, "app"), "build.gradle").writeText("apply plugin: 'com.android.application'")
        assertTrue(ApkActions.isAndroidGradleProject(root))
    }

    @Test
    fun `a web project, a bare folder and a missing one are not buildable`() {
        val web = dir("web").apply { File(this, "index.html").writeText("<html></html>") }
        val node = dir("node").apply { File(File(this, "app").apply { mkdirs() }, "package.json").writeText("{}") }
        assertFalse("web project must not offer Build APK", ApkActions.isAndroidGradleProject(web))
        assertFalse("node project must not offer Build APK", ApkActions.isAndroidGradleProject(node))
        assertFalse(ApkActions.isAndroidGradleProject(File(dir("empty"), "nope")))
    }

    @Test
    fun `the store is the project's own Android folder`() {
        val android = androidProject()
        val other = dir("other")
        val known = mapOf("ws-android" to android, "ws-other" to other)
        val project = workProject("p1", listOf("ws-other", "ws-android"))
        assertEquals(android, ApkActions.apkRoot(project, known))
    }

    @Test
    fun `a project with no Android folder gets no store`() {
        val known = mapOf("ws-web" to dir("web2"))
        assertNull(ApkActions.apkRoot(workProject("p2", listOf("ws-web")), known))
        assertNull("no root means nothing is listed", ApkActions.listApks(null))
    }

    @Test
    fun `a grant that is no longer known is skipped`() {
        val android = androidProject()
        assertNull(ApkActions.apkRoot(workProject("p3", listOf("missing", "ws-android")), emptyMap()))
        assertEquals(android, ApkActions.apkRoot(workProject("p3", listOf("missing", "ws-android")), mapOf("ws-android" to android)))
    }

    @Test
    fun `a project that has not built yet lists nothing, and is still buildable`() {
        val root = androidProject()
        assertEquals(emptyList<Any>(), ApkActions.listApks(root))
    }

    @Test
    fun `two projects never see each other's APKs`() {
        val a = androidProject()
        val b = androidProject()
        val storeA = com.androidharness.app.data.apks.ApkStore(a)
        val storeB = com.androidharness.app.data.apks.ApkStore(b)
        storeA.store(fakeApk(dir("build-a")), "1.0", 1, "debug")
        storeB.store(fakeApk(dir("build-b")), "2.0", 2, "release")

        val known = mapOf("ws-a" to a, "ws-b" to b)
        val listA = ApkActions.listApks(ApkActions.apkRoot(workProject("a", listOf("ws-a")), known))!!
        val listB = ApkActions.listApks(ApkActions.apkRoot(workProject("b", listOf("ws-b")), known))!!

        assertEquals(1, listA.size)
        assertEquals(1, listB.size)
        assertEquals("1.0", listA.single().versionName)
        assertEquals("2.0", listB.single().versionName)
        assertTrue("A's APK lives under A", listA.single().file.canonicalPath.startsWith(a.canonicalPath))
        assertTrue("B's APK lives under B", listB.single().file.canonicalPath.startsWith(b.canonicalPath))
    }

    @Test
    fun `the card's version line names both name and code`() {
        val root = androidProject()
        val stored = com.androidharness.app.data.apks.ApkStore(root).store(fakeApk(dir("b")), "1.13", 14, "debug")
        val apk = ApkActions.listApks(root)!!.single { it.file == stored }
        assertEquals("1.13 (14)", apk.label())
    }
}
