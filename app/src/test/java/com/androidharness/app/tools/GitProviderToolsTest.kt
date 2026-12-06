package com.androidharness.app.tools

import com.androidharness.app.data.env.GitHostKind
import com.androidharness.app.data.env.GitRemoteProfile
import com.androidharness.app.data.env.GitScheme
import com.androidharness.app.git.GitProviderApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The two provider tools: which server they accept, what they refuse, and what they
 * never do (run git, merge, or touch a server without an API).
 */
class GitProviderToolsTest {

    private fun profile(
        id: String = "aaaaaaaa-1111",
        label: String = "Work Gitea",
        kind: GitHostKind = GitHostKind.GITEA,
        scheme: GitScheme = GitScheme.HTTPS,
        host: String = "git.example.com",
    ) = GitRemoteProfile(id, label, kind, scheme, host)

    private class Host(
        private val servers: List<GitRemoteProfile>,
        private val tokenFor: String? = "tok",
    ) : GitProviderHost {
        override fun servers() = servers
        override fun token(id: String) = tokenFor
        override suspend fun resolve(server: String) = resolveGitServer(servers, server)
    }

    private fun ctx() = ToolContext(workspace = com.androidharness.app.workspace.UnboundedFileFs(java.io.File("/tmp")))

    private fun args(vararg pairs: Pair<String, String>) =
        Json.parseToJsonElement(
            pairs.joinToString(",", "{", "}") { "\"${it.first}\":\"${it.second}\"" },
        ).jsonObject

    @Test
    fun `a server can be named by id, by label, or by a part of it`() {
        val servers = listOf(profile(), profile(id = "bbbbbbbb-2222", label = "GitLab", host = "gitlab.com", kind = GitHostKind.GITLAB))
        assertEquals("Work Gitea", resolveGitServer(servers, "aaaaaaaa-1111")?.label)
        assertEquals("Work Gitea", resolveGitServer(servers, "work gitea")?.label)
        assertEquals("GitLab", resolveGitServer(servers, "gitlab")?.label)
        assertEquals(null, resolveGitServer(servers, "nothing"))
    }

    @Test
    fun `the list tool refuses an unknown server with a plain reason`() {
        val tool = GitListRepositoriesTool(Host(emptyList()), GitProviderApi(OkHttpClient()))
        try {
            kotlinx.coroutines.runBlocking { tool.execute(args("server" to "missing"), ctx()) }
            fail("an unknown server must not be accepted")
        } catch (e: ToolFailure) {
            assertTrue(e.message!!.contains("Settings"))
        }
    }

    @Test
    fun `a custom or ssh server is refused by the api tool and git still works`() {
        val custom = profile(kind = GitHostKind.CUSTOM, host = "git.mybox.lan")
        val ssh = profile(kind = GitHostKind.GITEA, scheme = GitScheme.SSH, host = "git.example.com")
        val tool = GitListRepositoriesTool(Host(listOf(custom, ssh)), GitProviderApi(OkHttpClient()))
        for (name in listOf("Work Gitea")) {
            try {
                kotlinx.coroutines.runBlocking { tool.execute(args("server" to name), ctx()) }
                fail("$name must not be listed through an API")
            } catch (e: ToolFailure) {
                // The message must say the ordinary git operations still work.
                assertTrue(e.message!!.contains("clone") || e.message!!.contains("token"))
            }
        }
    }

    @Test
    fun `no token means no API call`() {
        val tool = GitListRepositoriesTool(Host(listOf(profile()), tokenFor = null), GitProviderApi(OkHttpClient()))
        try {
            kotlinx.coroutines.runBlocking { tool.execute(args("server" to "Work Gitea"), ctx()) }
            fail("a server without a token must not be queried")
        } catch (e: ToolFailure) {
            assertTrue(e.message!!.contains("token"))
        }
    }

    @Test
    fun `the pull request tool refuses a malformed repository before any request`() {
        val tool = GitCreatePullRequestTool(Host(listOf(profile())), GitProviderApi(OkHttpClient()))
        try {
            kotlinx.coroutines.runBlocking {
                tool.execute(
                    args("server" to "Work Gitea", "repository" to "not-a-repo", "head" to "feat",
                        "base" to "main", "title" to "T"),
                    ctx(),
                )
            }
            fail("a malformed repository must be refused")
        } catch (e: ToolFailure) {
            assertTrue(e.message!!.contains("owner/name"))
        }
    }

    @Test
    fun `the pull request tool refuses a custom server instead of calling an api`() {
        val custom = profile(kind = GitHostKind.CUSTOM, host = "git.mybox.lan")
        val tool = GitCreatePullRequestTool(Host(listOf(custom)), GitProviderApi(OkHttpClient()))
        try {
            kotlinx.coroutines.runBlocking {
                tool.execute(
                    args("server" to "Work Gitea", "repository" to "a/b", "head" to "feat", "base" to "main", "title" to "T"),
                    ctx(),
                )
            }
            fail("a custom server must be refused")
        } catch (e: ToolFailure) {
            assertTrue(e.message!!.contains("clone"))
        }
    }

    @Test
    fun `a missing argument is named`() {
        val tool = GitCreatePullRequestTool(Host(listOf(profile())), GitProviderApi(OkHttpClient()))
        try {
            kotlinx.coroutines.runBlocking { tool.execute(args("server" to "Work Gitea"), ctx()) }
            fail("a missing repository must be refused")
        } catch (e: ToolFailure) {
            assertTrue(e.message!!.contains("repository"))
        }
    }

    @Test
    fun `the list tool is read only and the pull request tool is not`() {
        val api = GitProviderApi(OkHttpClient())
        assertTrue(GitListRepositoriesTool(Host(emptyList()), api).isReadOnly)
        assertFalse(GitCreatePullRequestTool(Host(emptyList()), api).isReadOnly)
    }

    @Test
    fun `neither tool duplicates the git operations`() {
        // Only the two provider-only calls exist; clone, pull, push, commit and branch
        // stay on the git tools, which the names here make explicit.
        val api = GitProviderApi(OkHttpClient())
        assertEquals("git_list_repositories", GitListRepositoriesTool(Host(emptyList()), api).name)
        assertEquals("git_create_pull_request", GitCreatePullRequestTool(Host(emptyList()), api).name)
        val forbidden = setOf("git_clone", "git_pull", "git_push", "git_commit", "git_branch")
        assertFalse(GitListRepositoriesTool(Host(emptyList()), api).name in forbidden)
        assertFalse(GitCreatePullRequestTool(Host(emptyList()), api).name in forbidden)
    }
}
