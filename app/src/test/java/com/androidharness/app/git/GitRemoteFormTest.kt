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

/** The server dialog's rules and the storage it feeds. */
class GitRemoteFormTest {

    private val hostKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIJl3dIe6Rc0TgK2FjGq3R0YbGm2lZq4XbKk1mM0pQqR"

    private fun form(
        label: String = "Work Gitea",
        kind: GitHostKind = GitHostKind.GITEA,
        scheme: GitScheme = GitScheme.HTTPS,
        host: String = "git.example.com",
        port: String = "",
        username: String = "ana",
        token: String = "tok",
        privateKey: String = "",
        knownHostKey: String = "",
        hasSavedSecret: Boolean = false,
        id: String? = null,
    ) = GitRemoteFormState(
        id = id, label = label, kind = kind, scheme = scheme, host = host, port = port,
        username = username, token = token, privateKey = privateKey,
        knownHostKey = knownHostKey, hasSavedSecret = hasSavedSecret,
    )

    private val existing = listOf(
        GitRemoteProfile("11111111-1111", "Work Gitea", GitHostKind.GITEA, GitScheme.HTTPS, "git.example.com"),
    )

    @Test
    fun `a complete https form saves with its token`() {
        // A new server on an address nobody else uses; the fixture below holds the
        // one that is already taken.
        assertNull(GitRemoteFormRules.validationError(form(host = "git2.example.com"), existing))
        val secrets = GitRemoteFormRules.secretsToWrite(form())
        assertEquals("tok", secrets.token)
        assertNull(secrets.privateKey)
    }

    @Test
    fun `a blank name or a duplicate address is refused`() {
        assertNotNull(GitRemoteFormRules.validationError(form(label = " "), emptyList()))
        // The same address as a saved server, added again, is refused with its name.
        val duplicate = GitRemoteFormRules.validationError(form(label = "Second"), existing)
        assertNotNull(duplicate)
        assertTrue(duplicate!!.contains("Work Gitea"))
        // Editing that same server is still fine.
        assertNull(GitRemoteFormRules.validationError(form(id = "11111111-1111"), existing))
        // A different port is a different server.
        assertNull(GitRemoteFormRules.validationError(form(port = "3000"), existing))
    }

    @Test
    fun `https without a token is refused unless one is already saved`() {
        assertNotNull(GitRemoteFormRules.validationError(form(token = ""), emptyList()))
        assertNull(GitRemoteFormRules.validationError(form(token = "", hasSavedSecret = true, id = "22222222-2222"), emptyList()))
    }

    @Test
    fun `ssh requires a key and a verified host key`() {
        val ssh = form(scheme = GitScheme.SSH, privateKey = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n")
        val noHostKey = GitRemoteFormRules.validationError(ssh, emptyList())
        assertNotNull(noHostKey)
        assertTrue(noHostKey!!.contains("host key"))

        val badHostKey = GitRemoteFormRules.validationError(ssh.copy(knownHostKey = "ssh-ed25519 short"), emptyList())
        assertNotNull(badHostKey)

        assertNull(GitRemoteFormRules.validationError(ssh.copy(knownHostKey = hostKey), emptyList()))
    }

    @Test
    fun `an ssh form without a key is refused`() {
        val ssh = form(scheme = GitScheme.SSH, privateKey = "", knownHostKey = hostKey)
        assertNotNull(GitRemoteFormRules.validationError(ssh, emptyList()))
    }

    @Test
    fun `host key lines are checked, not accepted blindly`() {
        assertTrue(GitRemoteFormRules.validKnownHostKey(hostKey))
        assertTrue(GitRemoteFormRules.validKnownHostKey("ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABB"))
        assertFalse(GitRemoteFormRules.validKnownHostKey(""))
        assertFalse(GitRemoteFormRules.validKnownHostKey("ssh-ed25519"))
        assertFalse(GitRemoteFormRules.validKnownHostKey("ssh-dss AAAAB3NzaC1kc3MAAACB"))
        assertFalse(GitRemoteFormRules.validKnownHostKey("ssh-ed25519 not base64 !! not"))
    }

    @Test
    fun `an existing server keeps its stored token when the field is empty`() {
        val editing = form(id = "11111111-1111", token = "", hasSavedSecret = true)
        val secrets = GitRemoteFormRules.secretsToWrite(editing)
        // Nothing to write: the stored value stays.
        assertNull(secrets.token)
        assertEquals("11111111-1111", editing.toProfile(editing.id)?.id)
    }

    @Test
    fun `clearing a token is explicit`() {
        val editing = form(id = "11111111-1111", token = "", hasSavedSecret = true)
        assertNull(GitRemoteFormRules.secretsToWrite(editing, clearToken = true).token)
        assertEquals("new", GitRemoteFormRules.secretsToWrite(editing.copy(token = "new")).token)
    }

    @Test
    fun `ssh writes a key and host key, never a token`() {
        val ssh = form(scheme = GitScheme.SSH, token = "should-not-be-used", privateKey = "KEY", knownHostKey = hostKey)
        val secrets = GitRemoteFormRules.secretsToWrite(ssh)
        assertNull(secrets.token)
        assertEquals("KEY", secrets.privateKey)
        assertEquals(hostKey, secrets.knownHosts)
    }

    @Test
    fun `the form round trips a profile and drops its secrets`() {
        val profile = GitRemoteProfile("33333333-3333", "GitLab", GitHostKind.GITLAB, GitScheme.HTTPS, "gitlab.com", null, "oauth2")
        val loaded = GitRemoteFormState().fromProfile(profile, hasToken = true, hasKey = false)
        assertEquals("GitLab", loaded.label)
        assertEquals("gitlab.com", loaded.host)
        assertEquals("oauth2", loaded.username)
        assertEquals("", loaded.token)
        assertEquals("", loaded.privateKey)
        assertTrue(loaded.hasSavedSecret)
        assertEquals(profile, loaded.toProfile(loaded.id))
    }

    @Test
    fun `a port that is not a number never reaches a profile`() {
        val broken = form(port = "abc")
        assertNull(broken.toProfile(broken.id))
        assertNotNull(GitRemoteFormRules.validationError(broken, emptyList()))
    }

    @Test
    fun `a custom server is not forced to have an api`() {
        val custom = form(kind = GitHostKind.CUSTOM, host = "git.mybox.lan", username = "git")
        assertNull(GitRemoteFormRules.validationError(custom, emptyList()))
        assertNull(GitRemoteProfiles.apiBase(custom.toProfile(custom.id)!!))
    }

    @Test
    fun `every saved profile stays isolated from the others`() {
        // Two servers, different tokens, both written into one config: each block
        // mentions only its own host and only its own token.
        val one = form(host = "git.example.com", token = "gitea-tok").toProfile()!!
        val two = form(kind = GitHostKind.GITLAB, host = "gitlab.com", username = "oauth2", token = "glpat-tok").toProfile()!!
        val sections = GitRemoteProfiles.urlRewriteSections(
            GitRemoteProfiles.httpsCredentials(
                listOf(
                    GitRemoteProfiles.GitRemoteAuth(one, token = "gitea-tok"),
                    GitRemoteProfiles.GitRemoteAuth(two, token = "glpat-tok"),
                ),
            ),
        )
        val lines = sections.lines().filter { it.contains("url \"") }
        assertEquals(2, lines.size)
        assertTrue(lines.any { it.contains("gitea-tok") && it.contains("git.example.com") })
        assertTrue(lines.any { it.contains("glpat-tok") && it.contains("gitlab.com") })
        assertFalse(lines.any { it.contains("gitea-tok") && it.contains("gitlab.com") })
    }
}
