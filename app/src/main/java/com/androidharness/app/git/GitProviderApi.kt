package com.androidharness.app.git

import com.androidharness.app.data.env.GitHostKind
import com.androidharness.app.data.env.GitRemoteProfile
import com.androidharness.app.data.env.GitRemoteProfiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * The provider-only calls, for GitHub, Gitea and GitLab.
 *
 * This is deliberately small and separate from the `git` operations: clone, pull,
 * push, commit and branch never come through here, because the git binary already
 * handles them for every server. What a Git server exposes through an API and not
 * through git is a pull request and the account's repository list.
 *
 * Errors surface as [GitProviderFailure] with the provider's own message, and the
 * token is never placed in a message, a URL or a log line: it travels only in the
 * request header, which OkHttp does not print.
 */
class GitProviderFailure(message: String) : Exception(message)

class GitProviderApi(private val client: OkHttpClient) {

    suspend fun listRepositories(profile: GitRemoteProfile, token: String): List<ProviderRepository> =
        withContext(Dispatchers.IO) {
            val body = call(profile, token, GitProviderRequests.repositoriesPath(profile.kind), method = "GET", payload = null)
            GitProviderRequests.parseRepositories(profile.kind, body)
        }

    suspend fun createPullRequest(
        profile: GitRemoteProfile,
        token: String,
        repository: String,
        head: String,
        base: String,
        title: String,
        body: String? = null,
    ): ProviderPullRequest = withContext(Dispatchers.IO) {
        val path = GitProviderRequests.pullRequestPath(profile.kind, repository)
        val payload = GitProviderRequests.pullRequestBody(profile.kind, head, base, title, body)
        val response = call(profile, token, path, method = "POST", payload = payload)
        GitProviderRequests.parsePullRequest(profile.kind, response)
            ?: throw GitProviderFailure("The server accepted the request but returned no pull request.")
    }

    /** True when this profile can use the API at all. */
    fun supports(profile: GitRemoteProfile): Boolean =
        GitProviderRequests.supportsApi(profile) && profile.kind != GitHostKind.CUSTOM

    private fun call(profile: GitRemoteProfile, token: String, path: String, method: String, payload: String?): String {
        val base = GitRemoteProfiles.apiBase(profile) ?: throw GitProviderFailure("This server has no API address.")
        if (token.isBlank()) throw GitProviderFailure("Add a token for this Git server first.")
        val url = base.trimEnd('/') + "/" + path.trimStart('/')
        val builder = Request.Builder().url(url).header("Accept", "application/json")
        GitProviderRequests.authHeaders(profile, token).forEach { (name, value) -> builder.header(name, value) }
        when (method) {
            "GET" -> builder.get()
            "POST" -> builder.post((payload ?: "{}").toRequestBody("application/json".toMediaType()))
            else -> throw GitProviderFailure("Unsupported method $method.")
        }
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw GitProviderFailure("$method ${profile.label}: ${response.code} ${providerMessage(text)}")
            }
            return text
        }
    }

    /** The provider's own error text, trimmed and never containing the request headers. */
    private fun providerMessage(body: String): String {
        val trimmed = body.trim().take(300)
        return trimmed.ifBlank { "(no message)" }
    }
}
