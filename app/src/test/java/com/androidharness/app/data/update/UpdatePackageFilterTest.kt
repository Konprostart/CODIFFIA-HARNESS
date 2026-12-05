package com.androidharness.app.data.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The package guard in `UpdateManager.selectRelease`.
 *
 * The first build of this project shipped under `com.androidharness.app` with version 4.1.
 * It sorts above every 1.x release, so without the guard it was offered as an update to the
 * renamed app forever, and installing it always failed. These tests pin the guard using the
 * real release payloads.
 */
class UpdatePackageFilterTest {

    private val codiffia = "com.codiffia.harness"

    private fun release(
        tag: String,
        asset: String,
        body: String = "",
        draft: Boolean = false,
    ): String {
        // Quotes and newlines in the notes have to be escaped to stay valid JSON.
        val escaped = body.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return """{"tag_name":"$tag","name":"$tag","body":"$escaped",""" +
            """"html_url":"https://github.com/o/r/releases/tag/$tag","draft":$draft,""" +
            """"assets":[{"name":"$asset","size":1000,"browser_download_url":""" +
            """"https://github.com/Konprostart/CODIFFIA-HARNESS/releases/download/$tag/$asset"}]}"""
    }

    private fun pick(json: String, installed: String? = codiffia): UpdateManager.LatestRelease? =
        UpdateManager.selectRelease(
            Json.parseToJsonElement("[$json]").jsonArray,
            listOf("arm64-v8a"),
            installed,
        )

    // The real notes of each release, trimmed to the package sentence they carry.
    private val v41Notes = "This APK uses package `com.androidharness.app` with **our own** signing key."
    private val v11Notes = "### Package\n\n`com.codiffia.harness`, versionCode 2. Installs beside an older"

    @Test
    fun `the 4_1 build under the old package is refused for the renamed app`() {
        val json = release("v4.1", "CODIFFIA-HARNESS-4.1-v41.apk", v41Notes)
        assertNull("4.1 targets com.androidharness.app", pick(json))
    }

    @Test
    fun `the compatible release is still offered`() {
        val json = release("v1.1", "CODIFFIA-HARNESS-1.1-v2.apk", v11Notes)
        val picked = pick(json)
        assertNotNull(picked)
        assertEquals("1.1", picked?.tag)
        assertEquals(codiffia, picked?.packageName)
    }

    @Test
    fun `a newer compatible release wins over an older one`() {
        val older = release("v1.1", "CODIFFIA-HARNESS-1.1-v2.apk", v11Notes)
        val newer = release("v1.2", "CODIFFIA-HARNESS-1.2-v3.apk", "`com.codiffia.harness`, versionCode 3")
        assertEquals("1.2", pick("$older,$newer")?.tag)
    }

    @Test
    fun `an incompatible higher version never beats a compatible lower one`() {
        // The exact regression: 4.1 sorts above 1.1 but must not be offered.
        val compatible = release("v1.1", "CODIFFIA-HARNESS-1.1-v2.apk", v11Notes)
        val wrongPackage = release("v9.9", "CODIFFIA-HARNESS-9.9.apk", "`com.androidharness.app`, versionCode 99")
        assertEquals("1.1", pick("$compatible,$wrongPackage")?.tag)
    }

    @Test
    fun `notes that name no package are kept and left for the APK check`() {
        // The notes are optional, so an unnamed package must not silently drop a release.
        val json = release("v1.2", "CODIFFIA-HARNESS-1.2-v3.apk", "Bug fixes and performance.")
        assertEquals("1.2", pick(json)?.tag)
        assertNull(pick(json)?.packageName)
    }

    @Test
    fun `an asset file name is never read as a package`() {
        // Real notes list "CODIFFIA-HARNESS-1.1-v2.apk.sha256", whose tail looks dotted.
        val body = "sha256sum CODIFFIA-HARNESS-1.1-v2.apk\n# 4af85d76..."
        assertNull(UpdateManager.declarePackage(body))
    }

    @Test
    fun `the package is read even when an asset name comes first`() {
        // The 1.1 notes open with the download list, then the package line.
        val body = "sha256sum CODIFFIA-HARNESS-1.1-v2.apk.sha256\n\n### Package\n\n`com.codiffia.harness`, versionCode 2"
        assertEquals("com.codiffia.harness", UpdateManager.declarePackage(body))
    }

    @Test
    fun `draft releases are still skipped`() {
        val json = release("v1.2", "CODIFFIA-HARNESS-1.2-v3.apk", "`com.codiffia.harness`", draft = true)
        assertNull(pick(json))
    }

    @Test
    fun `without an installed package the guard does not apply`() {
        // Existing callers that pass nothing keep the old behaviour.
        val json = release("v4.1", "CODIFFIA-HARNESS-4.1-v41.apk", v41Notes)
        assertEquals("4.1", pick(json, installed = null)?.tag)
    }
}
