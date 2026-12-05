package com.androidharness.app.github

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * GitHub release behaviour against a stubbed API: no network, no token, no real
 * publication. Every check reads the request the service actually built.
 */
class GitHubReleasesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val seen = mutableListOf<Request>()

    private fun client(status: Int, body: String) = OkHttpClient.Builder().addInterceptor { chain ->
        seen += chain.request()
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("stub")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }.build()

    /** The client property is private, but the constructor parameter is public. */
    private fun api(status: Int, body: String) = GitHubApi(client = client(status, body))

    private fun releaseJson(tag: String, assets: List<String> = emptyList()) = buildString {
        append("""{"tag_name":"$tag","name":"$tag","draft":false,"prerelease":false,""")
        append(""""upload_url":"https://uploads.github.com/repos/o/r/releases/1/assets{?name,label}",""")
        append(""""assets":[""")
        append(assets.joinToString(",") { """{"name":"$it"}""" })
        append("]}")
    }

    @Test
    fun `list reads tags, flags and assets`() = runBlocking {
        val releases = GitHubReleases(api(200, "[${releaseJson("v1.0", listOf("app.apk", "app.apk.sha256"))}]"))
        val found = releases.list("o/r", "token123")
        assertEquals(1, found.size)
        assertEquals("v1.0", found.single().tag)
        assertEquals(listOf("app.apk", "app.apk.sha256"), found.single().assetNames)
        assertTrue(found.single().line().contains("app.apk.sha256"))
        // The request carried the token in a header, never in the URL.
        assertTrue(seen.single().url.toString().startsWith("https://api.github.com/repos/o/r/releases"))
        assertEquals("Bearer token123", seen.single().header("Authorization"))
    }

    @Test
    fun `findByTag returns the release and null when the tag has none`() = runBlocking {
        val found = GitHubReleases(api(200, releaseJson("v1.0"))).findByTag("o/r", "v1.0", "t")
        assertEquals("v1.0", found?.tag)
        // A 404 for a tag without a release resolves to null instead of throwing.
        val missing = GitHubReleases(api(404, """{"message":"Not Found"}""")).findByTag("o/r", "v9", "t")
        assertNull(missing)
    }

    @Test
    fun `create posts the tag, notes and flags without inventing a tag`() = runBlocking {
        val releases = GitHubReleases(api(201, releaseJson("v1.0")))
        val created = releases.create("o/r", "tok", "v1.0", "Release 1.0", "# Notes", draft = true, prerelease = true)
        assertEquals("v1.0", created.tag)
        val body = seen.single().body?.let { request -> okio.Buffer().also { request.writeTo(it) }.readUtf8() }.orEmpty()
        assertTrue(body, body.contains("\"tag_name\":\"v1.0\""))
        assertTrue(body, body.contains("\"draft\":true"))
        assertTrue(body, body.contains("\"prerelease\":true"))
        assertTrue(body, body.contains("# Notes"))
        // Only a POST to the releases collection; no branches, no refs, no tags endpoint.
        assertEquals("POST", seen.single().method)
        assertTrue(seen.single().url.encodedPath.endsWith("/releases"))
    }

    @Test
    fun `uploadUrl comes from the API template`() = runBlocking {
        val url = GitHubReleases(api(200, releaseJson("v1.0"))).uploadUrl("o/r", "t", "v1.0")
        assertEquals("https://uploads.github.com/repos/o/r/releases/1/assets", url)
    }

    @Test
    fun `asset upload streams the file under the given name`() = runBlocking {
        val apk = File(tmp.root, "app.apk").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        val releases = GitHubReleases(api(201, """{"name":"app.apk"}"""))
        val name = releases.uploadAsset(
            "o/r", "tok", GitHubReleaseInfo("v1.0", "v1.0", false, false, emptyList()),
            apk, "app.apk", "application/vnd.android.package-archive",
            "https://uploads.github.com/repos/o/r/releases/1/assets",
        )
        assertEquals("app.apk", name)
        val request = seen.single()
        assertEquals("POST", request.method)
        assertTrue(request.url.toString().endsWith("?name=app.apk"))
        assertEquals("Bearer tok", request.header("Authorization"))
    }

    @Test
    fun `a rejected upload surfaces the GitHub message`() = runBlocking {
        val apk = File(tmp.root, "app.apk").apply { writeText("x") }
        try {
            GitHubReleases(api(422, """{"message":"Validation Failed"}""")).uploadAsset(
                "o/r", "tok", GitHubReleaseInfo("v1.0", "v1.0", false, false, emptyList()),
                apk, "app.apk", "application/octet-stream",
                "https://uploads.github.com/repos/o/r/releases/1/assets",
            )
            fail("Expected the upload to fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("Validation Failed"))
        }
    }
}
