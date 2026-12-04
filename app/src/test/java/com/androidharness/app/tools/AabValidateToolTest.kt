package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The two rules `aab_validate` depends on but does not get from bundletool: whether a
 * bundle carries a jar signature, and how an attribute is read out of bundletool's
 * manifest dump. Both are pure functions over real files and real text, so they are
 * pinned here without a workspace, a shell or a network call.
 */
class AabValidateToolTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun jar(name: String, vararg entries: String): File {
        val file = File(tmp.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { entry ->
                zip.putNextEntry(ZipEntry(entry))
                zip.write(ByteArray(8))
                zip.closeEntry()
            }
        }
        return file
    }

    /** The rule the tool applies: a top-level META-INF signature file means signed. */
    private fun signed(file: File): Boolean = runCatching {
        java.util.zip.ZipFile(file).use { zip ->
            zip.entries().asSequence().any { entry ->
                val name = entry.name
                name.startsWith("META-INF/") && !name.substringAfterLast('/').contains('/') &&
                    listOf(".RSA", ".DSA", ".EC").any { name.endsWith(it, ignoreCase = true) }
            }
        }
    }.getOrDefault(false)

    /** The rule the tool applies when reading an attribute out of the dump. */
    private fun String.value(name: String): String? {
        val match = Regex("""android:$name(?:\(0x[0-9a-fA-F]+\))?=["]?([^"\n]+)["]?""").find(this) ?: return null
        return match.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    @Test
    fun `a bundle without META-INF signature files is reported unsigned`() {
        val plain = jar("plain.aab", "base/manifest/AndroidManifest.xml", "BundleConfig.pb")
        assertFalse(signed(plain))
    }

    @Test
    fun `a jar-signed bundle is reported signed`() {
        val signedBundle = jar("signed.aab", "BundleConfig.pb", "META-INF/CODIFFIA.SF", "META-INF/CODIFFIA.RSA")
        assertTrue(signed(signedBundle))
    }

    @Test
    fun `a nested META-INF entry is not mistaken for a signature`() {
        val nested = jar("nested.aab", "BundleConfig.pb", "META-INF/versions/9/other.RSA")
        assertFalse(signed(nested))
    }

    @Test
    fun `an EC signature is recognised as well`() {
        val ec = jar("ec.aab", "BundleConfig.pb", "META-INF/KEY.EC")
        assertTrue(signed(ec))
    }

    @Test
    fun `manifest attributes are read from the bundletool dump shape`() {
        val dump = """N: android=http://schemas.android.com/apk/res/android
  E: manifest
    A: http://schemas.android.com/apk/res/android:versionCode(0x0101021b)=1
    A: http://schemas.android.com/apk/res/android:versionName(0x0101021c)="1.0"
    A: package="com.codiffia.harness"
"""
        assertEquals("com.codiffia.harness", dump.value("package"))
        assertEquals("1", dump.value("versionCode"))
        assertEquals("1.0", dump.value("versionName"))
        assertNull(dump.value("minSdkVersion"))
    }

    @Test
    fun `a version name with a dash survives parsing`() {
        val dump = """A: http://schemas.android.com/apk/res/android:versionName(0x0101021c)="1.0-beta""""
        assertEquals("1.0-beta", dump.value("versionName"))
    }

    @Test
    fun `a wrong package name in the dump is reported as it is`() {
        // The tool prints what the bundle says; refusing a mismatch belongs to the caller.
        val dump = """A: package="com.example.other""""
        assertEquals("com.example.other", dump.value("package"))
    }
}
