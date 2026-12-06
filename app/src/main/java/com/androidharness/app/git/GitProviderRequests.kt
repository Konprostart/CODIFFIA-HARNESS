package com.androidharness.app.git

import com.androidharness.app.data.env.GitHostKind
import com.androidharness.app.data.env.GitRemoteProfile
import com.androidharness.app.data.env.GitRemoteProfiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** One repository as the provider APIs describe it, reduced to what the app shows. */
data class ProviderRepository(
    val fullName: String,
    val cloneUrl: String?,
    val defaultBranch: String?,
    val private: Boolean,
)

/** A pull request (GitHub, Gitea) or merge request (GitLab) that was opened. */
data class ProviderPullRequest(val url: String?, val number: Long?, val title: String?)

/**
 * Request shapes for the provider APIs, kept free of Android and networking so the
 * exact URL, headers and body can be tested.
 *
 * Only the three calls the app actually needs are modelled: list the account's
 * repositories, open a pull request, and read who is signed in. Everything else
 * stays a normal `git` operation, which is provider-agnostic already.
 */
object GitProviderRequests {

    private val json = Json { ignoreUnknownKeys = true }

    /** False for a remote that has no API (plain SSH server, unknown product). */
    fun supportsApi(profile: GitRemoteProfile): Boolean = GitRemoteProfiles.apiBase(profile) != null

    /** GET path that lists the account's repositories. */
    fun repositoriesPath(kind: GitHostKind): String = when (kind) {
        GitHostKind.GITLAB -> "/projects?membership=true&per_page=50&order_by=last_activity_at"
        GitHostKind.GITHUB, GitHostKind.GITEA, GitHostKind.CUSTOM -> "/user/repos?per_page=50&sort=updated"
    }

    /** GET path that tells which account the token belongs to. */
    fun identityPath(kind: GitHostKind): String = when (kind) {
        GitHostKind.GITLAB -> "/user"
        else -> "/user"
    }

    /**
     * Path for opening a pull request. [repository] is `owner/name` (GitHub, Gitea)
     * or `group/project` (GitLab, which needs it percent-encoded as one segment).
     */
    fun pullRequestPath(kind: GitHostKind, repository: String): String {
        val repo = repository.trim().trim('/')
        require(repo.count { it == '/' } == 1 && repo.split('/').none { it.isBlank() }) {
            "Give the repository as owner/name."
        }
        return when (kind) {
            GitHostKind.GITLAB -> "/projects/${encode(repo)}/merge_requests"
            else -> "/repos/$repo/pulls"
        }
    }

    /** Body for opening a pull request, in the shape that provider accepts. */
    fun pullRequestBody(kind: GitHostKind, head: String, base: String, title: String, body: String?): String {
        require(head.isNotBlank()) { "A pull request needs a head branch." }
        require(base.isNotBlank()) { "A pull request needs a base branch." }
        require(title.isNotBlank() && title.length <= 200) { "Give the pull request a title of 1 to 200 characters." }
        return buildJsonObject {
            if (kind == GitHostKind.GITLAB) {
                put("source_branch", head)
                put("target_branch", base)
                put("title", title)
                put("description", body.orEmpty())
            } else {
                put("head", head)
                put("base", base)
                put("title", title)
                put("body", body.orEmpty())
            }
        }.toString()
    }

    /** Headers that carry the token for this provider's API. */
    fun authHeaders(profile: GitRemoteProfile, token: String): Map<String, String> {
        val (name, prefix) = GitRemoteProfiles.apiAuthHeader(profile)
        return when (profile.kind) {
            GitHostKind.GITLAB -> mapOf(name to token)
            else -> mapOf(name to "$prefix$token")
        }
    }

    /** Parses a repository list from any of the three providers. */
    fun parseRepositories(kind: GitHostKind, body: String): List<ProviderRepository> {
        val array = runCatching { json.parseToJsonElement(body) as? JsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            when (kind) {
                GitHostKind.GITLAB -> {
                    val name = obj.string("path_with_namespace") ?: return@mapNotNull null
                    ProviderRepository(
                        fullName = name,
                        cloneUrl = obj.string("http_url_to_repo"),
                        defaultBranch = obj.string("default_branch"),
                        private = obj.string("visibility") == "private",
                    )
                }
                else -> {
                    val name = obj.string("full_name") ?: return@mapNotNull null
                    ProviderRepository(name, obj.string("clone_url") ?: obj.string("html_url"), obj.string("default_branch"), obj.bool("private") == true)
                }
            }
        }
    }

    /** Parses the object returned after opening a pull request. */
    fun parsePullRequest(kind: GitHostKind, body: String): ProviderPullRequest? {
        val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        return when (kind) {
            GitHostKind.GITLAB -> ProviderPullRequest(
                url = obj.string("web_url"),
                number = obj.long("iid"),
                title = obj.string("title"),
            )
            else -> ProviderPullRequest(
                url = obj.string("html_url"),
                number = obj.long("number"),
                title = obj.string("title"),
            )
        }
    }

    /** A `group/project` path percent-encoded as one URL segment. */
    private fun encode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.jsonPrimitive?.contentOrNull?.toLongOrNull()

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
}
