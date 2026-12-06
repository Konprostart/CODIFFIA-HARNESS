package com.androidharness.app.git

import com.androidharness.app.data.env.GitHostKind
import com.androidharness.app.data.env.GitRemoteProfile
import com.androidharness.app.data.env.GitRemoteProfiles
import com.androidharness.app.data.env.GitScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The provider API shapes for GitHub, Gitea and GitLab, proven without a network. */
class GitProviderRequestsTest {

    private fun profile(kind: GitHostKind, host: String = "git.example.com", scheme: GitScheme = GitScheme.HTTPS) =
        GitRemoteProfile(id = "abcdefgh-1234", label = "S", kind = kind, scheme = scheme, host = host)

    @Test
    fun `github keeps its pull request shape`() {
        assertEquals("/repos/owner/repo/pulls", GitProviderRequests.pullRequestPath(GitHostKind.GITHUB, "owner/repo"))
        val body = GitProviderRequests.pullRequestBody(GitHostKind.GITHUB, "feat", "main", "Title", "Text")
        assertTrue(body.contains("\"head\":\"feat\""))
        assertTrue(body.contains("\"base\":\"main\""))
        assertTrue(body.contains("\"body\":\"Text\""))
    }

    @Test
    fun `gitea uses the same pull request path as github`() {
        assertEquals("/repos/owner/repo/pulls", GitProviderRequests.pullRequestPath(GitHostKind.GITEA, "owner/repo"))
        assertEquals("/user/repos?per_page=50&sort=updated", GitProviderRequests.repositoriesPath(GitHostKind.GITEA))
    }

    @Test
    fun `gitlab encodes the project path as one segment`() {
        assertEquals(
            "/projects/group%2Fproject/merge_requests",
            GitProviderRequests.pullRequestPath(GitHostKind.GITLAB, "group/project"),
        )
        val body = GitProviderRequests.pullRequestBody(GitHostKind.GITLAB, "feat", "main", "Title", null)
        assertTrue(body.contains("\"source_branch\":\"feat\""))
        assertTrue(body.contains("\"target_branch\":\"main\""))
        assertFalse(body.contains("\"head\""))
        assertEquals("/projects?membership=true&per_page=50&order_by=last_activity_at", GitProviderRequests.repositoriesPath(GitHostKind.GITLAB))
    }

    @Test
    fun `a malformed repository name is refused`() {
        for (bad in listOf("repo", "a/b/c", "/", "a/")) {
            val failed = runCatching { GitProviderRequests.pullRequestPath(GitHostKind.GITHUB, bad) }.isFailure
            assertTrue("$bad should be refused", failed)
        }
    }

    @Test
    fun `auth headers differ by provider`() {
        assertEquals(mapOf("PRIVATE-TOKEN" to "tok"), GitProviderRequests.authHeaders(profile(GitHostKind.GITLAB), "tok"))
        assertEquals(mapOf("Authorization" to "token tok"), GitProviderRequests.authHeaders(profile(GitHostKind.GITEA), "tok"))
        assertEquals(mapOf("Authorization" to "Bearer tok"), GitProviderRequests.authHeaders(profile(GitHostKind.GITHUB), "tok"))
    }

    @Test
    fun `custom and ssh servers have no api`() {
        assertNull(GitRemoteProfiles.apiBase(profile(GitHostKind.CUSTOM)))
        assertFalse(GitProviderRequests.supportsApi(profile(GitHostKind.CUSTOM)))
        assertFalse(GitProviderRequests.supportsApi(profile(GitHostKind.GITEA, scheme = GitScheme.SSH)))
        assertTrue(GitProviderRequests.supportsApi(profile(GitHostKind.GITEA)))
    }

    @Test
    fun `gitea and github repository lists parse`() {
        val body = """[{"full_name":"ana/app","clone_url":"https://git.example.com/ana/app.git","default_branch":"main","private":true}]"""
        val repos = GitProviderRequests.parseRepositories(GitHostKind.GITEA, body)
        assertEquals(1, repos.size)
        assertEquals("ana/app", repos[0].fullName)
        assertEquals("https://git.example.com/ana/app.git", repos[0].cloneUrl)
        assertEquals("main", repos[0].defaultBranch)
        assertTrue(repos[0].private)
        assertEquals(repos, GitProviderRequests.parseRepositories(GitHostKind.GITHUB, body))
    }

    @Test
    fun `gitlab repository list parses`() {
        val body = """[{"path_with_namespace":"group/app","http_url_to_repo":"https://gitlab.com/group/app.git","default_branch":"dev","visibility":"private"}]"""
        val repos = GitProviderRequests.parseRepositories(GitHostKind.GITLAB, body)
        assertEquals(1, repos.size)
        assertEquals("group/app", repos[0].fullName)
        assertEquals("dev", repos[0].defaultBranch)
        assertTrue(repos[0].private)
    }

    @Test
    fun `a pull request response parses for both shapes`() {
        val github = GitProviderRequests.parsePullRequest(
            GitHostKind.GITHUB,
            """{"html_url":"https://github.com/a/b/pull/7","number":7,"title":"Fix"}""",
        )
        assertNotNull(github)
        assertEquals(7L, github!!.number)
        val gitlab = GitProviderRequests.parsePullRequest(
            GitHostKind.GITLAB,
            """{"web_url":"https://gitlab.com/a/b/-/merge_requests/9","iid":9,"title":"Fix"}""",
        )
        assertNotNull(gitlab)
        assertEquals(9L, gitlab!!.number)
        assertEquals("https://gitlab.com/a/b/-/merge_requests/9", gitlab.url)
    }

    @Test
    fun `an unparsable body yields nothing instead of throwing`() {
        assertTrue(GitProviderRequests.parseRepositories(GitHostKind.GITEA, "oops").isEmpty())
        assertNull(GitProviderRequests.parsePullRequest(GitHostKind.GITHUB, "oops"))
    }
}
