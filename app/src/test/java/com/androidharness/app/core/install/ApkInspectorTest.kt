package com.androidharness.app.core.install

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An APK is checked from its own bytes before anyone is offered the installer.
 *
 * The fixtures are real zips with a real binary-XML manifest in them, written by the same
 * chunk layout AGP produces (string pool, resource map, start element), so the reader is
 * exercised on the shape that matters rather than on a hand-waved string.
 */
class ApkInspectorTest {

    private val dir: File = kotlin.io.path.createTempDirectory("apk-inspect").toFile()

    // --- fixture writers -----------------------------------------------------------

    // A chunk is type(2) headerSize(2) size(4) + header ints + body. headerSize counts the
    // eight fixed bytes AND the ints, and size counts the whole chunk. The Kotlin parser walks
    // one chunk to the next by adding size, so a wrong size hides every later chunk.
    private fun chunk(kind: Int, headerInts: IntArray, body: ByteArray = ByteArray(0)): ByteArray {
        val headerSize = 8 + headerInts.size * 4
        return le16(kind) + le16(headerSize) + le32(headerSize + body.size) +
            headerInts.fold(ByteArray(0)) { acc, i -> acc + le32(i) } + body
    }

    private fun le16(value: Int) = byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())
    private fun le32(value: Int) = le16(value and 0xFFFF) + le16((value ushr 16) and 0xFFFF)

    private fun concat(vararg parts: ByteArray): ByteArray = parts.fold(ByteArray(0)) { acc, part -> acc + part }

    /** A string pool in the UTF-8 form: offsets, then length-prefixed bytes per string. */
    private fun stringPool(strings: List<String>): ByteArray {
        val payload = java.io.ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        strings.forEachIndexed { i, s ->
            offsets[i] = payload.size()
            val bytes = s.toByteArray(Charsets.UTF_8)
            payload.write(bytes.size) // utf8 length, short form
            payload.write(bytes.size) // utf16 length, short form
            payload.write(bytes)
            payload.write(0)
        }
        val headerInts = intArrayOf(strings.size, 0, 0x100, 28 + strings.size * 4, 0) // utf8 flag set
        val body = offsets.fold(ByteArray(0)) { acc, o -> acc + le32(o) } + payload.toByteArray()
        return chunk(0x0001, headerInts, body)
    }

    /**
     * A `<manifest>` element with three attributes.
     *
     * Each attribute is ns(4) name(4) rawValue(4) typedValue{size(2) res0(1) dataType(1) data(4)},
     * and the element's ext is ns(4) name(4) attributeStart(2) attributeSize(2) attributeCount(2)
     * idIndex(2) classIndex(2) styleIndex(2).
     */
    private fun startElement(nameIndex: Int, attrs: List<List<Int>>): ByteArray {
        val suffix = attrs.fold(ByteArray(0)) { acc, a ->
            acc + le32(0xFFFFFFFF.toInt()) + le32(a[0]) + le32(a[1]) + le16(8) + byteArrayOf(0, a[2].toByte()) + le32(a[3])
        }
        val ext = le32(0xFFFFFFFF.toInt()) + le32(nameIndex) + le16(20) + le16(20) +
            le16(attrs.size) + le16(0) + le16(0) + le16(0)
        return chunk(0x0102, intArrayOf(), ext + suffix)
    }

    /**
     * A binary XML document whose `<manifest>` declares [packageName] and the version values.
     *
     * A null [packageName] leaves the `package` attribute out entirely, which is what a
     * manifest without an application id looks like: the inspector must report that instead of
     * reading whatever string happens to sit at index 0.
     */
    private fun manifestXml(packageName: String?, versionName: String?, versionCode: Int?): ByteArray {
        val strings = buildList {
            add("versionCode"); add("versionName"); add("package"); add("manifest")
            if (packageName != null) add(packageName)
            if (versionName != null) add(versionName)
        }
        val packageIndex = if (packageName != null) 4 else -1
        val versionNameIndex = if (versionName != null) (if (packageName != null) 5 else 4) else -1
        val attrs = buildList {
            // name index, raw value index, data type, data
            add(listOf(0, -1, 0x10, versionCode ?: -1))
            add(listOf(1, versionNameIndex, 0x03, versionNameIndex))
            if (packageIndex >= 0) add(listOf(2, -1, 0x03, packageIndex))
        }
        val body = concat(stringPool(strings), chunk(0x0180, intArrayOf(0x0101021b, 0x0101021c, 0x0101021d)), startElement(3, attrs))
        return chunk(0x0003, intArrayOf(3), body)
    }

    private fun apk(name: String, manifest: ByteArray?, stored: Boolean = false): File {
        val file = File(dir, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("res/raw/keep.txt").apply { method = ZipEntry.STORED; size = 3; crc = java.util.zip.CRC32().apply { update(byteArrayOf(1, 2, 3)) }.value })
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
            manifest?.let {
                zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zip.write(it)
                zip.closeEntry()
            }
            // Pad past the inspector's "too small to be an APK" floor (1 KiB). Deflate shrinks
            // zeroes and repeating patterns to almost nothing, so the filler is pseudo-random
            // with a fixed seed: the same file every run, and big enough on disk.
            zip.putNextEntry(ZipEntry("classes.dex"))
            val filler = java.util.Random(7)
            zip.write(ByteArray(2_000) { filler.nextInt(256).toByte() })
            zip.closeEntry()
        }
        return file
    }

    // --- verdicts ------------------------------------------------------------------

    @Test
    fun `a real APK reports its package and version`() {
        val apk = apk("good.apk", manifestXml("com.example.app", "1.2", 12))
        when (val verdict = ApkInspector.inspect(apk)) {
            is ApkInspector.Verdict.Usable -> {
                assertEquals("com.example.app", verdict.packageName)
                assertEquals("1.2", verdict.versionName)
                assertEquals(12, verdict.versionCode)
            }
            is ApkInspector.Verdict.Unusable -> {
                // The file itself is part of the failure message: a wrong verdict here is
                // usually about the archive, not about the manifest.
                val entries = runCatching {
                    java.util.zip.ZipFile(apk).use { zip -> zip.entries().toList().joinToString { e -> "${e.name}:${e.size}/${e.compressedSize}/${e.method}" } }
                }.getOrElse { "unreadable: ${it.message}" }
                throw AssertionError("${verdict.reason} | file=${apk.length()}B | entries=$entries")
            }
        }
    }

    @Test
    fun `a missing file is refused with its path`() {
        val verdict = ApkInspector.inspect(File(dir, "nope.apk"))
        assertTrue(verdict is ApkInspector.Verdict.Unusable)
        assertTrue((verdict as ApkInspector.Verdict.Unusable).reason.contains("nope.apk"))
    }

    @Test
    fun `a file that is not a zip is refused`() {
        val file = File(dir, "notes.apk").apply { writeText("just text, not an archive ".repeat(60)) }
        val verdict = ApkInspector.inspect(file)
        assertTrue((verdict as ApkInspector.Verdict.Unusable).reason.contains("not a zip"))
    }

    @Test
    fun `a zip without a manifest is refused`() {
        val verdict = ApkInspector.inspect(apk("no-manifest.apk", null))
        assertTrue((verdict as ApkInspector.Verdict.Unusable).reason.contains("AndroidManifest.xml"))
    }

    @Test
    fun `a manifest without a package name is refused`() {
        val verdict = ApkInspector.inspect(apk("no-package.apk", manifestXml(null, "1.0", 1)))
        assertTrue((verdict as ApkInspector.Verdict.Unusable).reason.contains("package name"))
    }

    @Test
    fun `a single segment package name is refused`() {
        val verdict = ApkInspector.inspect(apk("bad-package.apk", manifestXml("harness", "1.0", 1)))
        assertTrue((verdict as ApkInspector.Verdict.Unusable).reason.contains("unusable package name"))
    }

    @Test
    fun `a too small file is refused before it is read as a zip`() {
        val file = File(dir, "tiny.apk").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }
        assertTrue((ApkInspector.inspect(file) as ApkInspector.Verdict.Unusable).reason.contains("bytes"))
    }

    @Test
    fun `a directory is not an APK`() {
        val folder = File(dir, "folder.apk").apply { mkdirs() }
        assertFalse(ApkInspector.inspect(folder) is ApkInspector.Verdict.Usable)
    }
}
