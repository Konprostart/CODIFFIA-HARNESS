package com.androidharness.app.data.env

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The universal Git remote rules: what a saved server may contain, which token may
 * reach which host, and what the generated config and SSH material look like.
 */
class GitRemoteProfilesTest {

    private fun profile(
        id: String = "abcdefgh-1234",
        label: String = "Server",
        kind: GitHostKind = GitHostKind.GITEA,
        scheme: GitScheme = GitScheme.HTTPS,
        host: String = "git.example.com",
        port: Int? = null,
        username: String? = null,
        apiBase: String? = null,
    ) = GitRemoteProfile(id, label, kind, scheme, host, port, username, apiBase)

    @Test
    fun `github output is unchanged when no other host is registered`() {
        val withoutToken = GitHubProvision.gitConfigBody(null)
        assertEquals(withoutToken, GitHubProvision.gitConfigBody(null, emptyList()))
        val withToken = GitHubProvision.gitConfigBody("ghp_TOKEN")
        assertEquals(withToken, GitHubProvision.gitConfigBody("ghp_TOKEN", emptyList()))
        assertTrue(withToken.contains("insteadOf = https://github.com/"))
        assertFalse(withToken.contains("git.example.com"))
    }

    @Test
    fun `each host gets only its own token`() {
        val sections = GitRemoteProfiles.urlRewriteSections(
            listOf(
                GitHttpsCredential("git.example.com", null, "ana", "gitea-token"),
                GitHttpsCredential("gitlab.com", null, "oauth2", "glpat-token"),
            ),
        )
        assertTrue(sections.contains("https://ana:gitea-token@git.example.com/"))
        assertTrue(sections.contains("https://oauth2:glpat-token@gitlab.com/"))
        // A token appears exactly once, next to its own host, and never with another.
        assertEquals(1, Regex("gitea-token").findAll(sections).count())
        assertEquals(1, Regex("glpat-token").findAll(sections).count())
        assertFalse(sections.lines().any { it.contains("gitea-token") && it.contains("gitlab.com") })
        assertFalse(sections.lines().any { it.contains("glpat-token") && it.contains("git.example.com") })
    }

    @Test
    fun `github token never reaches another host and vice versa`() {
        val body = GitHubProvision.gitConfigBody(
            "ghp_GITHUB",
            listOf(GitHttpsCredential("git.example.com", null, null, "gitea-token")),
        )
        val lines = body.lines()
        assertTrue(lines.any { it.contains("ghp_GITHUB") && it.contains("github.com") })
        assertTrue(lines.any { it.contains("gitea-token") && it.contains("git.example.com") })
        assertFalse(lines.any { it.contains("ghp_GITHUB") && it.contains("git.example.com") })
        assertFalse(lines.any { it.contains("gitea-token") && it.contains("github.com") })
    }

    @Test
    fun `a host with no token gets no rewrite`() {
        val credentials = GitRemoteProfiles.httpsCredentials(
            listOf(
                GitRemoteProfiles.GitRemoteAuth(profile(host = "git.example.com"), token = null),
                GitRemoteProfiles.GitRemoteAuth(profile(host = "git2.example.com"), token = "   "),
            ),
        )
        assertTrue(credentials.isEmpty())
        assertEquals("", GitRemoteProfiles.urlRewriteSections(emptyList()))
    }

    @Test
    fun `the port is part of the rewrite and the default one is omitted`() {
        val custom = GitRemoteProfiles.urlRewriteSections(
            listOf(GitHttpsCredential("git.example.com", 3000, null, "tok")),
        )
        assertTrue(custom.contains("https://tok@git.example.com:3000/"))
        val standard = GitRemoteProfiles.urlRewriteSections(
            listOf(GitHttpsCredential("git.example.com", 443, null, "tok")),
        )
        assertFalse(standard.contains(":443"))
    }

    @Test
    fun `the token user follows the provider`() {
        assertNull(GitRemoteProfiles.httpsUserFor(profile(kind = GitHostKind.GITHUB)))
        assertEquals("oauth2", GitRemoteProfiles.httpsUserFor(profile(kind = GitHostKind.GITLAB)))
        assertEquals("ana", GitRemoteProfiles.httpsUserFor(profile(kind = GitHostKind.GITLAB, username = "ana")))
        assertEquals("ana", GitRemoteProfiles.httpsUserFor(profile(kind = GitHostKind.GITEA, username = "ana")))
        assertNull(GitRemoteProfiles.httpsUserFor(profile(kind = GitHostKind.GITEA)))
    }

    @Test
    fun `a host must be a bare host name`() {
        assertNull(GitRemoteProfiles.invalidReason(profile(host = "git.example.com")))
        assertNull(GitRemoteProfiles.invalidReason(profile(host = "192.168.1.10", username = "git")))
        // A pasted URL, a path or a port must be rejected rather than partly rewritten.
        for (bad in listOf("https://git.example.com", "git.example.com/repo", "git.example.com:3000", "git example.com", "-oProxyCommand=x")) {
            assertNotNull("$bad should be refused", GitRemoteProfiles.invalidReason(profile(host = bad)))
        }
    }

    @Test
    fun `a bad id, port, user or api address is refused`() {
        assertNotNull(GitRemoteProfiles.invalidReason(profile(id = "short id")))
        assertNotNull(GitRemoteProfiles.invalidReason(profile(port = 0)))
        assertNotNull(GitRemoteProfiles.invalidReason(profile(port = 70000)))
        assertNotNull(GitRemoteProfiles.invalidReason(profile(username = "a b")))
        assertNotNull(GitRemoteProfiles.invalidReason(profile(apiBase = "ftp://x")))
        assertNull(GitRemoteProfiles.invalidReason(profile(apiBase = "https://git.example.com/api/v1")))
    }

    @Test
    fun `ssh needs a user outside localhost`() {
        assertNotNull(GitRemoteProfiles.invalidReason(profile(scheme = GitScheme.SSH, host = "git.example.com")))
        assertNull(GitRemoteProfiles.invalidReason(profile(scheme = GitScheme.SSH, host = "git.example.com", username = "git")))
        assertNull(GitRemoteProfiles.invalidReason(profile(scheme = GitScheme.SSH, host = "localhost")))
    }

    @Test
    fun `ssh config pins the key the hosts file and strict checking`() {
        val config = GitRemoteProfiles.sshConfig(
            listOf(
                GitRemoteProfiles.SshHostEntry("git.example.com", 2222, "git", "/p/home/.ssh/codiffia-a", "/p/home/.ssh/known"),
                GitRemoteProfiles.SshHostEntry("git2.example.com", null, null, "/p/home/.ssh/codiffia-b", "/p/home/.ssh/known"),
            ),
        )
        assertTrue(config.contains("Host git.example.com"))
        assertTrue(config.contains("  Port 2222"))
        assertTrue(config.contains("  User git"))
        assertTrue(config.contains("  IdentityFile /p/home/.ssh/codiffia-a"))
        assertTrue(config.contains("  IdentitiesOnly yes"))
        assertTrue(config.contains("  StrictHostKeyChecking yes"))
        assertTrue(config.contains("  UserKnownHostsFile /p/home/.ssh/known"))
        assertTrue(config.contains("  PasswordAuthentication no"))
        // No Port line for the default port.
        assertFalse(config.contains("Port 22\n"))
        // Sorted for a stable file.
        assertTrue(config.indexOf("git.example.com") < config.indexOf("git2.example.com"))
    }

    @Test
    fun `only well formed host keys reach the known hosts file`() {
        val good = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIJl3dIe6Rc0TgK2FjGq3R0YbGm2lZq4XbKk1mM0pQqR"
        val body = GitRemoteProfiles.knownHostsBody(
            listOf(
                GitRemoteProfiles.GitRemoteAuth(
                    profile(scheme = GitScheme.SSH, host = "git.example.com", username = "git"),
                    knownHosts = "evil.example.com $good\nnot a key\necdsa-sha2-nistp256 AAA",
                ),
            ),
        )
        assertTrue(body.startsWith("git.example.com ssh-ed25519 "))
        // The pasted host name is replaced by the configured one.
        assertFalse(body.contains("evil.example.com"))
        // Rejected: too few fields, unknown type, short key.
        assertEquals(1, body.lines().count { it.isNotBlank() })
    }

    @Test
    fun `ssh command is quoted and never trusts an unknown host`() {
        val cmd = GitRemoteProfiles.sshCommand("/p it's/.ssh/key", "/p/known hosts", 2222, "git", "git.example.com")
        assertTrue(cmd.startsWith("ssh "))
        assertTrue(cmd.contains("-o StrictHostKeyChecking=yes"))
        assertTrue(cmd.contains("-o BatchMode=yes"))
        assertTrue(cmd.contains("-p 2222"))
        assertTrue(cmd.contains("git@git.example.com"))
        // A quote inside a path must not break out of the argument.
        assertTrue(cmd.contains("'/p it'\\''s/.ssh/key'"))
    }

    @Test
    fun `remote urls carry no credential`() {
        val https = GitRemoteProfiles.remoteUrl(profile(host = "git.example.com", port = 3000), "owner/repo")
        assertEquals("https://git.example.com:3000/owner/repo.git", https)
        assertFalse(https.contains("@"))
        val ssh = GitRemoteProfiles.remoteUrl(
            profile(scheme = GitScheme.SSH, host = "git.example.com", username = "git", port = 2222),
            "owner/repo",
        )
        assertEquals("ssh://git@git.example.com:2222/owner/repo.git", ssh)
    }

    @Test
    fun `api bases follow the product and custom servers have none`() {
        assertEquals("https://api.github.com", GitRemoteProfiles.apiBase(profile(kind = GitHostKind.GITHUB)))
        assertEquals("https://git.example.com/api/v1", GitRemoteProfiles.apiBase(profile(kind = GitHostKind.GITEA)))
        assertEquals("https://gitlab.com/api/v4", GitRemoteProfiles.apiBase(profile(kind = GitHostKind.GITLAB, host = "gitlab.com")))
        assertNull(GitRemoteProfiles.apiBase(profile(kind = GitHostKind.CUSTOM)))
        assertEquals(
            "https://git.example.com/sub/api/v1",
            GitRemoteProfiles.apiBase(profile(kind = GitHostKind.GITEA, apiBase = "https://git.example.com/sub/api/v1/")),
        )
    }

    @Test
    fun `saved profiles round trip without any credential`() {
        val profiles = listOf(profile(), profile(id = "12345678-abcd", kind = GitHostKind.GITLAB, host = "gitlab.com"))
        val text = GitRemoteProfiles.encode(profiles)
        assertEquals(profiles, GitRemoteProfiles.decode(text))
        assertFalse(text.contains("token"))
        assertFalse(text.contains("key"))
    }

    @Test
    fun `an unreadable or invalid entry is dropped instead of crashing`() {
        assertTrue(GitRemoteProfiles.decode(null).isEmpty())
        assertTrue(GitRemoteProfiles.decode("not json").isEmpty())
        assertTrue(GitRemoteProfiles.decode("[{\"id\":\"x\"}]").isEmpty())
    }

    @Test
    fun `schema does not serialise credentials`() {
        // The stored type has no field a token or a key could hide in.
        val fields = GitRemoteProfile::class.java.declaredFields.map { it.name.lowercase() }
        assertFalse(fields.any { it.contains("token") || it.contains("password") || it.contains("secret") || it.contains("key") })
    }
}
