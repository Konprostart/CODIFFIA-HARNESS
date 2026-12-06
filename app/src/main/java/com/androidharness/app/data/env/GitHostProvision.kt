package com.androidharness.app.data.env

import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * Puts the credentials for the registered Git servers where the shell's `git` can
 * use them, and nowhere else.
 *
 * Two transports only:
 *
 *  - HTTPS never sees a credential helper here (this toolchain cannot exec one), so
 *    authentication is a URL rewrite in the global git config, one block per host,
 *    each carrying only that host's token. [GitHubProvision] still owns the file;
 *    this object owns the SSH half.
 *  - SSH gets a generated `~/.ssh/config` with one block per host: the key file, a
 *    pinned known-hosts file, `IdentitiesOnly`, and `StrictHostKeyChecking=yes`.
 *    An unknown host fails instead of being trusted, which is the same rule the SSH
 *    workspace already enforces before it authenticates.
 *
 * Everything written here lives inside the toolchain prefix (`<prefix>/home/.ssh`),
 * never in a project, so a project backup cannot carry a key and a project cannot
 * read another project's credential.
 */
object GitHostProvision {

    /** Directory holding the generated SSH material, relative to the toolchain prefix. */
    const val SSH_DIR = "home/.ssh"

    /** The key file name for one saved server. The prefix marks it as managed. */
    private const val KEY_PREFIX = "codiffia-"

    const val CONFIG_FILE = "config"
    const val KNOWN_HOSTS_FILE = "codiffia_known_hosts"

    fun sshDir(prefix: File): File = File(prefix, SSH_DIR)

    fun keyFile(prefix: File, id: String): File = File(sshDir(prefix), "$KEY_PREFIX$id")

    /**
     * Writes the SSH material for [remotes] and removes keys for servers that no
     * longer exist. Idempotent: identical input leaves the files untouched.
     *
     * Nothing here runs when no SSH server is registered, so an HTTPS-only setup
     * behaves exactly as before.
     */
    fun materialize(prefix: File, remotes: List<GitRemoteProfiles.GitRemoteAuth>) {
        val ssh = remotes.filter { it.profile.scheme == GitScheme.SSH }
        if (ssh.isEmpty() && !sshDir(prefix).isDirectory) return
        val dir = sshDir(prefix).apply { mkdirs() }
        val wanted = mutableSetOf<String>()

        for (auth in ssh) {
            val key = auth.privateKey?.trim().orEmpty()
            if (key.isEmpty()) continue
            val file = keyFile(prefix, auth.profile.id)
            wanted += file.name
            val body = if (key.endsWith("\n")) key else "$key\n"
            if (!file.exists() || file.readText() != body) writePrivate(file, body)
        }

        // A key for a deleted server must not linger: it is still a usable credential.
        dir.listFiles { f -> f.isFile && f.name.startsWith(KEY_PREFIX) }?.forEach { existing ->
            if (existing.name !in wanted) existing.delete()
        }

        val entries = ssh.mapNotNull { auth ->
            if (auth.privateKey.isNullOrBlank()) return@mapNotNull null
            if (GitRemoteProfiles.invalidReason(auth.profile) != null) return@mapNotNull null
            GitRemoteProfiles.SshHostEntry(
                host = GitRemoteProfiles.normalizeHost(auth.profile.host),
                port = auth.profile.port,
                user = auth.profile.username,
                keyPath = keyFile(prefix, auth.profile.id).absolutePath,
                knownHostsPath = File(dir, KNOWN_HOSTS_FILE).absolutePath,
            )
        }

        val config = File(dir, CONFIG_FILE)
        val configBody = GitRemoteProfiles.sshConfig(entries)
        if (configBody.isNotBlank()) {
            if (!config.exists() || config.readText() != configBody) writePrivate(config, configBody)
        }

        val knownHostsBody = GitRemoteProfiles.knownHostsBody(ssh)
        val knownHosts = File(dir, KNOWN_HOSTS_FILE)
        if (knownHostsBody.isNotBlank()) {
            if (!knownHosts.exists() || knownHosts.readText() != knownHostsBody) writePrivate(knownHosts, knownHostsBody)
        }
    }

    /** Writes a file only the app (and a same-uid shell) can read. */
    private fun writePrivate(f: File, text: String) {
        f.parentFile?.mkdirs()
        val fd = Os.open(
            f.absolutePath,
            OsConstants.O_CREAT or OsConstants.O_WRONLY or OsConstants.O_TRUNC,
            0x180 /* 0600 */,
        )
        try {
            val bytes = text.toByteArray(Charsets.UTF_8)
            Os.write(fd, bytes, 0, bytes.size)
        } finally {
            Os.close(fd)
        }
    }
}
