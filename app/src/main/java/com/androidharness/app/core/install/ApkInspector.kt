package com.androidharness.app.core.install

import java.io.File
import java.io.RandomAccessFile

/**
 * An APK, read just far enough to know what it is before anyone offers to install it.
 *
 * The platform installer is user-confirmed: CODIFFIA hands it a file and the person decides.
 * Everything here answers "is this the app I think it is" from the file itself, so a wrong
 * path, a truncated download or an APK for a different package is caught before the installer
 * screen appears instead of after it fails with a number.
 *
 * Two layout facts are all that is needed, and both are fixed by the format:
 *  - a zip's end-of-central-directory record ends the file and lists where the central
 *    directory starts, so `AndroidManifest.xml` can be found without unzipping anything;
 *  - inside the APK the manifest is binary XML, and the string pool it starts with is the
 *    text table every element name and attribute value comes from. The package id is the
 *    value of the `package` attribute, which for a manifest is the second string in the pool
 *    after a resource map, so it is read by following the same descriptors AGP writes.
 */
object ApkInspector {

    /** The zip signature every APK starts with: a local file header for the first entry. */
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    /**
     * Why an APK cannot be installed, in words a person can act on.
     *
     * Each case is distinct on purpose: "not a zip" and "not Android's manifest" send someone
     * to different places, and a generic "invalid APK" sends them nowhere.
     */
    sealed interface Verdict {
        data class Usable(val packageName: String, val versionName: String?, val versionCode: Int?) : Verdict
        data class Unusable(val reason: String) : Verdict
    }

    /**
     * Reads [apk] and reports what it declares.
     *
     * Never throws: a missing file, a directory, a zip without a manifest and a manifest that
     * does not parse are all verdicts, because this runs from a tool that must explain itself.
     */
    fun inspect(apk: File): Verdict {
        if (!apk.exists()) return Verdict.Unusable("No file at ${apk.path}.")
        if (!apk.isFile) return Verdict.Unusable("${apk.name} is not a file.")
        if (apk.length() < 1_024) return Verdict.Unusable("${apk.name} is only ${apk.length()} bytes; an APK is much larger.")
        val head = ByteArray(ZIP_MAGIC.size)
        val read = runCatching { RandomAccessFile(apk, "r").use { raf -> raf.read(head); } }.getOrDefault(-1)
        if (read < 0) return Verdict.Unusable("${apk.name} could not be read.")
        if (!head.contentEquals(ZIP_MAGIC)) return Verdict.Unusable("${apk.name} is not a zip archive, so it is not an APK.")

        val manifest = runCatching { readEntry(apk, MANIFEST) }.getOrNull()
            ?: return Verdict.Unusable("${apk.name} has no AndroidManifest.xml, so Android cannot install it.")
        val parsed = runCatching { parseManifest(manifest) }.getOrNull()
            ?: return Verdict.Unusable("${apk.name} has a manifest Android cannot read.")
        if (parsed.packageName.isBlank()) return Verdict.Unusable("${apk.name} does not declare a package name.")
        if (!PACKAGE.matches(parsed.packageName)) {
            return Verdict.Unusable("${apk.name} declares an unusable package name \"${parsed.packageName}\".")
        }
        return Verdict.Usable(parsed.packageName, parsed.versionName, parsed.versionCode)
    }

    /** What a manifest declares, in the terms `aapt2 dump badging` reports. */
    data class Declared(val packageName: String, val versionName: String?, val versionCode: Int?)

    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    private const val MANIFEST = "AndroidManifest.xml"

    // --- zip ---------------------------------------------------------------------------

    /** The bytes of one stored entry, read through the local header the central directory names. */
    private fun readEntry(apk: File, name: String): ByteArray? = RandomAccessFile(apk, "r").use { raf ->
        val eocd = findEndOfCentralDirectory(raf) ?: return null
        val entries = le16(raf, eocd + 10)
        var cursor = le32(raf, eocd + 16).toLong()
        val want = name.toByteArray(Charsets.UTF_8)
        repeat(entries) {
            if (le32(raf, cursor) != 0x02014b50L) return null
            val method = le16(raf, cursor + 10)
            val compressedSize = le32(raf, cursor + 20)
            val nameLength = le16(raf, cursor + 28)
            val extraLength = le16(raf, cursor + 30)
            val commentLength = le16(raf, cursor + 32)
            val localOffset = le32(raf, cursor + 42)
            val entryName = ByteArray(nameLength).also { raf.seek(cursor + 46); raf.readFully(it) }
            if (entryName.contentEquals(want)) {
                // The local header repeats the name and extra lengths; the data starts after them.
                val localNameLength = le16(raf, localOffset.toLong() + 26)
                val localExtraLength = le16(raf, localOffset.toLong() + 28)
                val dataStart = localOffset.toLong() + 30 + localNameLength + localExtraLength
                raf.seek(dataStart)
                val raw = ByteArray(compressedSize.toInt())
                raf.readFully(raw)
                return if (method == 0) raw else inflate(raw)
            }
            cursor += 46L + nameLength + extraLength + commentLength
        }
        null
    }

    /** The end-of-central-directory record is at the end, after an optional zip comment. */
    private fun findEndOfCentralDirectory(raf: RandomAccessFile): Long? {
        val tail = minOf(raf.length(), 65_557L).toInt()
        val start = raf.length() - tail
        val buffer = ByteArray(tail)
        raf.seek(start)
        raf.readFully(buffer)
        for (i in tail - 22 downTo 0) {
            if (buffer[i] == 0x50.toByte() && buffer[i + 1] == 0x4B.toByte() &&
                buffer[i + 2] == 0x05.toByte() && buffer[i + 3] == 0x06.toByte()
            ) {
                return start + i
            }
        }
        return null
    }

    private fun inflate(raw: ByteArray): ByteArray? = runCatching {
        java.util.zip.Inflater().run {
            setInput(raw)
            val out = java.io.ByteArrayOutputStream(raw.size * 4)
            val chunk = ByteArray(8_192)
            while (!finished()) {
                val n = inflate(chunk)
                if (n == 0) break
                out.write(chunk, 0, n)
            }
            end()
            out.toByteArray()
        }
    }.getOrNull()

    /** The same little-endian reads, over a byte array: binary XML is already in memory. */
    private fun le16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)

    private fun le32(bytes: ByteArray, at: Int): Long {
        var value = 0L
        for (i in 0 until 4) value = value or ((bytes[at + i].toLong() and 0xFF) shl (8 * i))
        return value
    }

    private fun le16(raf: RandomAccessFile, at: Long): Int {
        raf.seek(at)
        return raf.readUnsignedByte() or (raf.readUnsignedByte() shl 8)
    }

    private fun le32(raf: RandomAccessFile, at: Long): Long {
        raf.seek(at)
        var value = 0L
        for (shift in 0..24 step 8) value = value or (raf.readUnsignedByte().toLong() shl shift)
        return value
    }

    // --- binary XML --------------------------------------------------------------------

    /**
     * The package name, and the version strings when they are plain values.
     *
     * Version name and code live in `android:versionName` / `android:versionCode`, which in a
     * manifest are resource references or inline integers, so they are reported only when the
     * manifest gives a literal. The package name is always a literal, and it is the value the
     * installer checks, so that is the fact this function exists for.
     */
    internal fun parseManifest(xml: ByteArray): Declared? {
        val strings = stringPool(xml) ?: return null
        var packageName = ""
        var versionName: String? = null
        var versionCode: Int? = null
        val count = le16(xml, 8)
        var offset = le16(xml, 2)
        repeat(count) {
            if (offset + 8 > xml.size) return@repeat
            val type = le16(xml, offset)
            val headerSize = le16(xml, offset + 2)
            val size = le32(xml, offset + 4).toInt()
            if (size <= 0 || offset + size > xml.size) return@repeat
            if (type == 0x0102) { // START_ELEMENT
                val ext = offset + headerSize
                val name = strings.getOrNull(le32(xml, ext + 4).toInt())?.takeIf { it == "manifest" }
                if (name != null) {
                    val attrStart = le16(xml, ext + 8)
                    val attrSize = le16(xml, ext + 10)
                    val attrCount = le16(xml, ext + 12)
                    for (i in 0 until attrCount) {
                        val at = ext + attrStart + i * attrSize
                        val attrName = strings.getOrNull(le32(xml, at + 4).toInt()).orEmpty()
                        // Attr: ns(4) name(4) rawValue(4) typedValue{size(2) res0(1) dataType(1) data(4)}
                        val dataType = xml.getOrNull(at + 15)?.toInt()?.and(0xFF) ?: continue
                        val data = le32(xml, at + 16)
                        when (attrName) {
                            // `package` is always a literal string: its index is in the same slot.
                            "package" -> packageName = strings.getOrNull(data.toInt()).orEmpty()
                            "versionName" -> versionName = if (dataType == 0x03) strings.getOrNull(data.toInt()) else null
                            "versionCode" -> versionCode = if (dataType == 0x10 || dataType == 0x11) data.toInt() else null
                        }
                    }
                    return Declared(packageName, versionName, versionCode)
                }
            }
            offset += size
        }
        return Declared(packageName, versionName, versionCode)
    }

    /** Every string in the chunk's pool, by index. */
    private fun stringPool(xml: ByteArray): List<String>? {
        if (le16(xml, 0) != 0x0003) return null
        var offset = le16(xml, 2)
        val count = le16(xml, 8)
        repeat(count) {
            val type = le16(xml, offset)
            val headerSize = le16(xml, offset + 2)
            val size = le32(xml, offset + 4).toInt()
            if (type == 0x0001) return readPool(xml, offset, headerSize, size)
            offset += size
            if (offset + 8 > xml.size) return null
        }
        return null
    }

    private fun readPool(xml: ByteArray, start: Int, headerSize: Int, size: Int): List<String> {
        val stringCount = le32(xml, start + 8).toInt()
        val utf8 = le32(xml, start + 16) and 0x100L != 0L
        val stringsStart = start + le32(xml, start + 20).toInt()
        val offsets = IntArray(stringCount) { i -> le32(xml, start + headerSize + i * 4).toInt() }
        return offsets.map { rel ->
            val at = stringsStart + rel
            if (at >= start + size || at >= xml.size) "" else if (utf8) utf8String(xml, at) else utf16String(xml, at)
        }
    }

    /** UTF-8 pools store a utf16 length, then a utf8 length, each 1 or 2 bytes. */
    private fun utf8String(xml: ByteArray, at: Int): String {
        var p = at
        if (xml[p].toInt() and 0x80 != 0) p += 2 else p += 1
        var length = xml[p].toInt() and 0xFF
        p += 1
        if (length and 0x80 != 0) {
            length = ((length and 0x7F) shl 8) or (xml[p].toInt() and 0xFF)
            p += 1
        }
        return String(xml, p, minOf(length, xml.size - p), Charsets.UTF_8)
    }

    /** UTF-16 pools store a length, then code units, each 1 or 2 units. */
    private fun utf16String(xml: ByteArray, at: Int): String {
        var p = at
        var length = le16(xml, p)
        p += 2
        if (length and 0x8000 != 0) {
            length = ((length and 0x7FFF) shl 16) or le16(xml, p)
            p += 2
        }
        val units = minOf(length, (xml.size - p) / 2)
        return String(CharArray(units) { i -> (le16(xml, p + i * 2).toChar()) })
    }
}
