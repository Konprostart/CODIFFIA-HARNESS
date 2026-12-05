package com.androidharness.app.github

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/** One published or draft release, as far as the tool needs to show it. */
data class GitHubReleaseInfo(
    val tag: String,
    val name: String,
    val draft: Boolean,
    val prerelease: Boolean,
    val assetNames: List<String>,
) {
    fun line(): String = buildString {
        append(tag)
        if (name.isNotBlank() && name != tag) append(" — ").append(name)
        if (draft) append(" [draft]")
        if (prerelease) append(" [prerelease]")
        append(" · ").append(if (assetNames.isEmpty()) "no assets" else assetNames.joinToString(", "))
    }
}

/**
 * Create and inspect GitHub releases over the authenticated API.
 *
 * Deliberately narrow: it lists, creates and uploads. There is no edit, no delete
 * and no asset removal, so a mistyped argument can never rewrite published work.
 */
class GitHubReleases(private val api: GitHubApi) {

    suspend fun list(repository: String, token: String, limit: Int = 20): List<GitHubReleaseInfo> {
        val body = api.get("/repos/$repository/releases?per_page=$limit", token)
        return (body as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::info) }
    }

    /** The release for [tag], or null when the tag has no release yet. */
    suspend fun findByTag(repository: String, tag: String, token: String): GitHubReleaseInfo? =
        runCatching { api.get("/repos/$repository/releases/tags/$tag", token) }
            .getOrNull()
            ?.let { (it as? JsonObject)?.let(::info) }

    /**
     * Creates a release for an existing tag. The tag is never created here: [tag]
     * must already point at a commit, so a typo cannot invent a ref.
     */
    suspend fun create(
        repository: String,
        token: String,
        tag: String,
        name: String,
        body: String,
        draft: Boolean,
        prerelease: Boolean,
    ): GitHubReleaseInfo {
        val payload = buildJsonObject {
            put("tag_name", tag)
            put("name", name.ifBlank { tag })
            put("body", body)
            put("draft", draft)
            put("prerelease", prerelease)
        }
        val created = api.post("/repos/$repository/releases", token, payload)
        return info(created as? JsonObject ?: error("GitHub returned an unreadable release."))
    }

    /** Uploads [file] to [release] as a named asset and returns the asset name. */
    suspend fun uploadAsset(
        repository: String,
        token: String,
        release: GitHubReleaseInfo,
        file: File,
        assetName: String,
        mimeType: String,
        uploadUrl: String,
    ): String {
        require(file.isFile) { "Asset '${file.name}' does not exist." }
        require(assetName.isNotBlank()) { "Asset name must not be empty." }
        val result = api.uploadAsset(uploadUrl, token, assetName, mimeType, file)
        return (result as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull ?: assetName
    }

    /** The upload endpoint for [release], read from the API rather than rebuilt by hand. */
    suspend fun uploadUrl(repository: String, token: String, tag: String): String? {
        val body = api.get("/repos/$repository/releases/tags/$tag", token) as? JsonObject ?: return null
        val template = body["upload_url"]?.jsonPrimitive?.contentOrNull ?: return null
        // The template ends with "{?name,label}".
        return template.substringBefore("{")
    }

    private fun info(root: JsonObject): GitHubReleaseInfo = GitHubReleaseInfo(
        tag = root["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        name = root["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        draft = root["draft"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false,
        prerelease = root["prerelease"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false,
        assetNames = (root["assets"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull },
    )
}
