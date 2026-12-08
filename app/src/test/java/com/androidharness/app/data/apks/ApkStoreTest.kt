package com.androidharness.app.data.apks

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-project APK store.
 *
 * The two rules that matter are isolation and survival: one project's builds are invisible
 * to another's, and a second build never removes the first one's APK. Both are checked on
 * real temporary folders, because that is what the code actually does.
 */
class ApkStoreTest {

    private fun project(): File = Files.createTempDirectory("appstore").toFile()

    private fun fakeApk(dir: File, name: String = "app-debug.apk", bytes: Int = 128): File =
        File(dir, name).apply { parentFile.mkdirs(); writeBytes(ByteArray(bytes) { 7 }) }

    @Test
    fun `a build is filed under its own project and version`() {
        val root = project()
        val built = fakeApk(project())
        val stored = ApkStore(root).store(built, "1.2", 5, "debug")
        assertTrue(stored.isFile)
        assertEquals(
            File(File(File(root, ".harness"), "apk"), "1.2-5/debug/app-debug.apk").path,
            stored.path,
        )
    }

    @Test
    fun `a version name cannot escape the project folder`() {
        val root = project()
        val store = ApkStore(root)
        val built = fakeApk(project())
        for (hostile in listOf("../../etc", "1/../../x", " ", "a b")) {
            val stored = store.store(built, hostile, 1, "debug")
            assertTrue("'$hostile' must stay inside the project", stored.canonicalPath.startsWith(root.canonicalPath + File.separator))
        }
    }

    @Test
    fun `two builds of different versions both survive`() {
        val root = project()
        val store = ApkStore(root)
        store.store(fakeApk(project()), "1.0", 1, "debug")
        store.store(fakeApk(project()), "1.1", 2, "debug")
        val all = store.list()
        assertEquals(2, all.size)
        assertEquals(2, all.first().versionCode)
        assertEquals("1.0", all.last().versionName)
    }

    @Test
    fun `debug and release of one version are separate`() {
        val root = project()
        val store = ApkStore(root)
        store.store(fakeApk(project(), "app-debug.apk"), "1.0", 1, "debug")
        store.store(fakeApk(project(), "app-release.apk"), "1.0", 1, "release")
        val variants = store.list().map { it.variant }.toSet()
        assertEquals(setOf("debug", "release"), variants)
        assertEquals(1, store.latest("release")!!.versionCode)
    }

    @Test
    fun `rebuilding the same version replaces only its own file`() {
        val root = project()
        val store = ApkStore(root)
        store.store(fakeApk(project(), "app-debug.apk", 100), "1.0", 1, "debug")
        store.store(fakeApk(project(), "app-debug.apk", 300), "1.0", 1, "debug")
        val all = store.list()
        assertEquals(1, all.size)
        assertEquals(300, all.single().sizeBytes)
    }

    @Test
    fun `two projects never see each other's builds`() {
        val a = project()
        val b = project()
        ApkStore(a).store(fakeApk(project()), "1.0", 1, "debug")
        assertTrue("the second project starts empty", ApkStore(b).list().isEmpty())
        assertNull(ApkStore(b).latest())
        assertEquals(1, ApkStore(a).list().size)
    }

    @Test
    fun `a project with no builds reports nothing rather than inventing one`() {
        val store = ApkStore(project())
        assertTrue(store.list().isEmpty())
        assertNull(store.latest())
        assertNull(store.latest("debug"))
    }

    @Test
    fun `a hand-made folder that does not parse is skipped`() {
        val root = project()
        val store = ApkStore(root)
        store.store(fakeApk(project()), "1.0", 1, "debug")
        File(store.base, "nonsense").mkdirs()
        File(File(store.base, "nonsense"), "x.apk").writeText("x")
        assertEquals(1, store.list().size)
    }

    @Test
    fun `storing refuses an APK that was not produced`() {
        val store = ApkStore(project())
        val empty = File(project(), "empty.apk").apply { writeText("") }
        assertTrue(runCatching { store.store(empty, "1.0", 1, "debug") }.isFailure)
        assertTrue(runCatching { store.store(File(project(), "missing.apk"), "1.0", 1, "debug") }.isFailure)
    }

    @Test
    fun `the newest build is listed first`() {
        val root = project()
        val store = ApkStore(root)
        val older = store.store(fakeApk(project()), "1.0", 1, "debug")
        older.setLastModified(1_000_000)
        val newer = store.store(fakeApk(project()), "1.1", 2, "debug")
        newer.setLastModified(2_000_000)
        assertEquals(2, store.list().first().versionCode)
    }

    // --- reading Gradle's own output ---------------------------------------------------

    @Test
    fun `a Gradle debug build is found and an unsigned one is ignored`() {
        val module = project()
        fakeApk(File(module, "build/outputs/apk/debug"), "app-debug.apk")
        fakeApk(File(module, "build/outputs/apk/debug"), "app-debug-unsigned.apk")
        val found = ApkStore.apkCandidates(module, "debug")
        assertEquals(1, found.size)
        assertEquals("app-debug.apk", found.single().name)
    }

    @Test
    fun `a flavoured build under a folder named for the variant is found`() {
        val module = project()
        fakeApk(File(module, "build/outputs/apk/release/free"), "app-free-release.apk")
        assertEquals(1, ApkStore.apkCandidates(module, "release").size)
    }

    @Test
    fun `a module with no build output returns nothing`() {
        assertTrue(ApkStore.apkCandidates(project(), "debug").isEmpty())
    }

    @Test
    fun `the module folder prefers app and falls back to the project root`() {
        val root = project()
        assertEquals(root.path, ApkStore.moduleDir(root).path)
        File(root, "app").mkdirs()
        assertTrue(ApkStore.moduleDir(root).path.endsWith("app"))
        assertFalse(ApkStore.moduleDir(root).path == root.path)
    }
}
