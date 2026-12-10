package com.androidharness.app.data.apks

import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A project that builds with its own `build-apk.sh` files a real APK.
 *
 * The rule being pinned: an exit code of 0 is not a build. There has to be a file, it has to
 * be new, and it has to be the one the script says it wrote — otherwise the screen says so
 * instead of showing an APK that was never produced or was left over from last time.
 */
class ScriptApkBuildTest {

    private val root: File = createTempDirectory("script-build").toFile()

    private fun project(manifest: Boolean = true, script: Boolean = true): File {
        if (manifest) File(root, "AndroidManifest.xml").writeText("<manifest package=\"com.example.app\"/>")
        if (script) File(root, "build-apk.sh").writeText("#!/system/bin/sh\n")
        return root
    }

    /** A file that passes the zip check: the four local-header bytes and enough length. */
    private fun apk(relative: String, bytes: Int = 4_096): File {
        val file = File(root, relative)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(bytes - 4))
        return file
    }

    @Test
    fun `a manifest plus a script is a script project`() {
        project()
        assertTrue(ScriptApkBuild.isScriptProject(root))
        assertEquals(File(root, "build-apk.sh"), ScriptApkBuild.scriptOf(root))
    }

    @Test
    fun `a manifest alone or a script alone is not`() {
        // Each case starts from an empty folder: the first one leaves a manifest behind,
        // which would make the second case a "both files present" project by accident.
        project(script = false)
        assertFalse(ScriptApkBuild.isScriptProject(root))
        root.listFiles().orEmpty().forEach { it.delete() }
        project(manifest = false, script = true)
        assertFalse(ScriptApkBuild.isScriptProject(root))
    }

    @Test
    fun `the APK line names the output`() {
        project()
        val apk = apk("build/app.apk")
        val declared = ScriptApkBuild.declaredPath(root, "...\nAPK: build/app.apk\nDone\n")
        assertEquals(apk.canonicalFile, declared)
    }

    @Test
    fun `an absolute path inside the project is accepted`() {
        project()
        val apk = apk("out/app.apk")
        assertEquals(apk.canonicalFile, ScriptApkBuild.declaredPath(root, "APK: ${apk.absolutePath}"))
    }

    @Test
    fun `the last APK line wins`() {
        project()
        val first = apk("intermediate.apk")
        val second = apk("final.apk")
        assertEquals(second.canonicalFile, ScriptApkBuild.declaredPath(root, "APK: ${first.name}\nAPK: ${second.name}"))
    }

    @Test
    fun `no APK line means no declared path`() {
        project()
        assertNull(ScriptApkBuild.declaredPath(root, "BUILD SUCCESSFUL"))
    }

    @Test
    fun `a declared file that is not there is a failure, not a build`() {
        project()
        val result = ScriptApkBuild.resolve(root, "APK: build/missing.apk\n", emptySet(), 0L)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("no file is there"))
    }

    @Test
    fun `a declared non-apk file is refused`() {
        project()
        File(root, "build").mkdirs()
        File(root, "build/app.aab").writeBytes(ByteArray(4_096))
        val result = ScriptApkBuild.resolve(root, "APK: build/app.aab", emptySet(), 0L)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("not an .apk"))
    }

    @Test
    fun `a script that wrote nothing fails even with a clean exit`() {
        project()
        val result = ScriptApkBuild.resolve(root, "BUILD SUCCESSFUL\n", ScriptApkBuild.snapshot(root), System.currentTimeMillis())
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("no APK was written"))
    }

    @Test
    fun `a leftover APK from an earlier build is not this build`() {
        project()
        apk("old.apk")
        val before = ScriptApkBuild.snapshot(root)
        val startedAt = System.currentTimeMillis()
        val result = ScriptApkBuild.resolve(root, "BUILD SUCCESSFUL", before, startedAt)
        assertTrue(result.isFailure)
    }

    @Test
    fun `a newly written APK without an APK line is found`() {
        project()
        val before = ScriptApkBuild.snapshot(root)
        val startedAt = System.currentTimeMillis() - 100
        val fresh = apk("out/fresh.apk")
        fresh.setLastModified(System.currentTimeMillis())
        val result = ScriptApkBuild.resolve(root, "BUILD SUCCESSFUL", before, startedAt)
        assertEquals(fresh.canonicalFile, result.getOrNull()?.canonicalFile)
    }

    @Test
    fun `the app's own APK store is not treated as build output`() {
        project()
        apk(".harness/apk/1.0-1/debug/app.apk")
        val found = ScriptApkBuild.apksUnder(root).map { it.name }
        assertFalse(".harness/apk/1.0-1/debug/app.apk" in found)
        assertTrue(found.isEmpty())
    }

    @Test
    fun `the store check rejects a file that is not a zip`() {
        project()
        val text = File(root, "fake.apk").apply { writeText("x".repeat(4_096)) }
        assertTrue(ScriptApkBuild.checkReadable(text)!!.contains("not a zip"))
        assertNull(ScriptApkBuild.checkReadable(apk("real.apk")))
    }

    @Test
    fun `a script command is recognised and filed as the variant it names`() {
        assertTrue(ApkStore.isScriptCommand("sh build-apk.sh"))
        assertTrue(ApkStore.isScriptCommand("./build-apk.sh -v"))
        assertFalse(ApkStore.isScriptCommand("./gradlew assembleDebug"))
        assertEquals("release", ApkStore.scriptVariant("sh build-apk.sh release"))
        assertEquals("debug", ApkStore.scriptVariant("sh build-apk.sh"))
    }

    @Test
    fun `a gradle task is still read the way it was`() {
        assertEquals("debug", ApkStore.variantOf("./gradlew assembleDebug"))
        assertEquals("release", ApkStore.variantOf("./gradlew :app:assembleRelease"))
        assertNull(ApkStore.variantOf("sh build-apk.sh"))
    }
}
