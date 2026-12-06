package com.androidharness.app.data.env

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Which product a remote belongs to. Only decides the API shape and default token user. */
enum class GitHostKind { GITHUB, GITEA, GITLAB, CUSTOM }

/** How the shell reaches the remote. */
enum class GitScheme { HTTPS, SSH }

/**
 * One Git server the user registered, independent of any project.
 *
 * The profile holds only what is not secret: where the server is and how to reach
 * it. The token and the private key live in the app's encrypted preferences, keyed
 * by [id], so a profile can be exported, logged or shown in a dialog without
 * carrying a credential with it. Every field is validated before it can reach a
 * shell command or a git config line.
 */
@Serializable
data class GitRemoteProfile(
    val id: String,
    val label: String,
    val kind: GitHostKind = GitHostKind.CUSTOM,
    val scheme: GitScheme = GitScheme.HTTPS,
    /** Host only: no scheme, no user, no path, no port. */
    val host: String,
    /** Explicit port, or null for the scheme default. */
    val port: Int? = null,
    /** The user part of the HTTPS credential, or the SSH login. */
    val username: String? = null,
    /** API root when it is not the product default, for example a self-hosted Gitea sub-path. */
    val apiBase: String? = null,
) {
    /** True when this profile needs the port spelled out in a URL or an SSH command. */
    val usesDefaultPort: Boolean
        get() = port == null || (scheme == GitScheme.HTTPS && port == 443) || (scheme == GitScheme.SSH && port == 22)
}

/** Everything the git config needs to authenticate one HTTPS host. */
data class GitHttpsCredential(
    val host: String,
    val port: Int?,
    val username: String?,
    val token: String,
)

/**
 * Pure rules for the universal Git remotes: validation, the git config section that
 * carries a token, the SSH command line, and the stored form of a profile.
 *
 * No Android type appears here on purpose. The same code decides what a saved
 * profile may contain and what text reaches `etc/gitconfig`, so it can be tested
 * without a device, and the tests prove the rules rather than the environment.
 */
object GitRemoteProfiles {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** A host name, IPv4 literal, or bracketed IPv6 literal. Never a URL. */
    private val HOST = Regex("""^[A-Za-z0-9]([A-Za-z0-9._-]{0,252})$|^[0-9]{1,3}(\.[0-9]{1,3}){3}$|^\[[0-9A-Fa-f:]{2,45}]$""")

    /** A user name that is safe inside a URL, an SSH target and a config line. */
    private val USER = Regex("""^[A-Za-z0-9._@-]{1,64}$""")

    /**
     * Host as it must be stored: scheme, user info, port, path and whitespace are
     * removed, and anything left that is not a host name is refused rather than
     * silently rewritten, so a pasted URL cannot smuggle a different server in.
     */
    fun normalizeHost(input: String): String {
        var value = input.trim()
        value = value.substringAfter("://", value)
        if ('@' in value) value = value.substringAfterLast('@')
        if ('/' in value) value = value.substringBefore('/')
        if (value.count { it == ':' } == 1) value = value.substringBefore(':')
        return value.trim().lowercase()
    }

    /** The reason a profile cannot be saved, or null when it is usable. */
    fun invalidReason(profile: GitRemoteProfile): String? {
        if (profile.id.isBlank()) return "This remote has no id."
        if (!profile.id.matches(Regex("[A-Za-z0-9-]{8,64}"))) return "This remote has an unusable id."
        if (profile.label.isBlank() || profile.label.length > 60) return "Give the remote a name of 1 to 60 characters."
        val host = normalizeHost(profile.host)
        if (host.isEmpty()) return "Enter the server address."
        if (host != profile.host) return "Store only the host, without a scheme, a path or a port."
        if (!HOST.matches(host) || host.startsWith("-")) return "'$host' is not a host name."
        val port = profile.port
        if (port != null && (port < 1 || port > 65535)) return "The port must be between 1 and 65535."
        if (profile.scheme == GitScheme.SSH && profile.username.isNullOrBlank() && host != "localhost") {
            return "SSH needs a user name, for example git."
        }
        val user = profile.username
        if (user != null && !USER.matches(user)) return "'$user' is not a usable user name."
        val api = profile.apiBase
        if (api != null) {
            if (!api.startsWith("https://") && !api.startsWith("http://")) return "The API address must start with https://."
            if (api.any { it.isWhitespace() }) return "The API address cannot contain spaces."
        }
        return null
    }

    /** Throws when [profile] is unusable; used before saving or provisioning. */
    fun requireValid(profile: GitRemoteProfile) {
        invalidReason(profile)?.let { throw IllegalArgumentException(it) }
    }

    /**
     * The user a token must be sent as. GitLab accepts only `oauth2` for a personal
     * access token over HTTPS; Gitea accepts the account name, or the token itself
     * when no account is given; GitHub accepts the token alone, which is what the
     * 1.x build has always written.
     */
    fun httpsUserFor(profile: GitRemoteProfile): String? = when (profile.kind) {
        GitHostKind.GITHUB -> null
        GitHostKind.GITLAB -> profile.username?.takeIf { it.isNotBlank() } ?: "oauth2"
        GitHostKind.GITEA -> profile.username?.takeIf { it.isNotBlank() }
        GitHostKind.CUSTOM -> profile.username?.takeIf { it.isNotBlank() }
    }

    /**
     * One `[url "..."] insteadOf ...` block per host that has a token.
     *
     * The rewrite is what authenticates HTTPS without a credential helper, which
     * this toolchain cannot exec. Each host gets only its own token, so a Gitea
     * token can never be offered to github.com. Output is sorted by host so the
     * file content is stable and a drift check can compare it byte for byte.
     */
    fun urlRewriteSections(credentials: List<GitHttpsCredential>): String = buildString {
        for (credential in credentials.sortedWith(compareBy({ it.host }, { it.port ?: 0 }))) {
            val token = credential.token.trim()
            if (token.isEmpty()) continue
            val host = normalizeHost(credential.host)
            if (host.isEmpty() || !HOST.matches(host)) continue
            val urlPort = credential.port?.takeIf { it != 443 }?.let { ":$it" } ?: ""
            val user = credential.username?.takeIf { it.isNotBlank() }
            val authority = when {
                user != null -> "$user:$token@$host$urlPort"
                else -> "$token@$host$urlPort"
            }
            append("[url \"https://$authority/\"]\n")
            append("\tinsteadOf = https://$host$urlPort/\n")
            // Rewriting the bare host too keeps a URL without a trailing path working.
            if (urlPort.isEmpty()) append("\tinsteadOf = https://$host\n")
        }
    }

    /**
     * GIT_SSH_COMMAND for a profile: one explicit key, no agent fallback, and a
     * pinned known_hosts file. `StrictHostKeyChecking=yes` means an unknown host
     * fails the clone instead of trusting it, which is the same rule the SSH
     * workspace already applies before it authenticates.
     */
    fun sshCommand(keyPath: String, knownHostsPath: String, port: Int?, user: String?, host: String): String {
        val target = listOfNotNull(user?.takeIf { it.isNotBlank() }, normalizeHost(host)).joinToString("@")
        val args = mutableListOf(
            "ssh",
            "-i ${quote(keyPath)}",
            "-o IdentitiesOnly=yes",
            "-o BatchMode=yes",
            "-o StrictHostKeyChecking=yes",
            "-o ${quote("UserKnownHostsFile=$knownHostsPath")}",
            "-o PasswordAuthentication=no",
        )
        if (port != null && port != 22) args += "-p $port"
        args += quote(target)
        return args.joinToString(" ")
    }

    /** Same rule for the URL the user actually clones. */
    fun remoteUrl(profile: GitRemoteProfile, repositoryPath: String): String {
        val path = repositoryPath.trim().trimStart('/').removeSuffix(".git")
        val suffix = if (path.isEmpty()) "" else "/$path" + ".git"
        return when (profile.scheme) {
            GitScheme.HTTPS -> {
                val port = profile.port?.takeIf { it != 443 }?.let { ":$it" } ?: ""
                "https://${normalizeHost(profile.host)}$port$suffix"
            }
            GitScheme.SSH -> {
                val user = profile.username?.takeIf { it.isNotBlank() } ?: "git"
                val port = profile.port?.takeIf { it != 22 }?.let { ":$it" } ?: ""
                "ssh://$user@${normalizeHost(profile.host)}$port$suffix"
            }
        }
    }

    /** API root for the provider features; null when the profile has none. */
    fun apiBase(profile: GitRemoteProfile): String? {
        profile.apiBase?.takeIf { it.isNotBlank() }?.trimEnd('/')?.let { return it }
        if (profile.scheme != GitScheme.HTTPS) return null
        val host = normalizeHost(profile.host)
        val port = profile.port?.takeIf { it != 443 }?.let { ":$it" } ?: ""
        return when (profile.kind) {
            GitHostKind.GITHUB -> "https://api.github.com"
            GitHostKind.GITEA -> "https://$host$port/api/v1"
            GitHostKind.GITLAB -> "https://$host$port/api/v4"
            GitHostKind.CUSTOM -> null
        }
    }

    /** Header the provider expects for a token in its API, never used by the shell. */
    fun apiAuthHeader(profile: GitRemoteProfile): Pair<String, String> = when (profile.kind) {
        GitHostKind.GITLAB -> "PRIVATE-TOKEN" to ""
        GitHostKind.GITEA -> "Authorization" to "token "
        GitHostKind.GITHUB -> "Authorization" to "Bearer "
        GitHostKind.CUSTOM -> "Authorization" to "Bearer "
    }

    /** Profiles as they are stored: no token, no key, no password anywhere. */
    fun encode(profiles: List<GitRemoteProfile>): String =
        json.encodeToString(kotlinx.serialization.builtins.ListSerializer(GitRemoteProfile.serializer()), profiles)

    /** Saved profiles, skipping any entry that no longer validates. */
    fun decode(text: String?): List<GitRemoteProfile> {
        if (text.isNullOrBlank()) return emptyList()
        val parsed = runCatching { json.decodeFromString<List<GitRemoteProfile>>(text) }.getOrElse { return emptyList() }
        return parsed.filter { invalidReason(it) == null }.distinctBy { it.id }
    }

    /**
     * One saved host with its credential material. Built from the encrypted store and
     * handed to the provisioner; never written to a project or to a log.
     */
    data class GitRemoteAuth(
        val profile: GitRemoteProfile,
        val token: String? = null,
        /** OpenSSH private key text, already in the app's encrypted preferences. */
        val privateKey: String? = null,
        /** The host key lines the user checked, one per line as `host type base64`. */
        val knownHosts: String? = null,
    )

    /** The HTTPS credentials that deserve a rewrite line: token present and host valid. */
    fun httpsCredentials(auths: List<GitRemoteAuth>): List<GitHttpsCredential> = auths.mapNotNull { auth ->
        if (auth.profile.scheme != GitScheme.HTTPS) return@mapNotNull null
        if (invalidReason(auth.profile) != null) return@mapNotNull null
        val token = auth.token?.trim().orEmpty()
        if (token.isEmpty()) return@mapNotNull null
        GitHttpsCredential(
            host = normalizeHost(auth.profile.host),
            port = auth.profile.port,
            username = httpsUserFor(auth.profile),
            token = token,
        )
    }

    /** One entry of the generated `~/.ssh/config`. */
    data class SshHostEntry(
        val host: String,
        val port: Int?,
        val user: String?,
        val keyPath: String,
        val knownHostsPath: String,
    )

    /**
     * `~/.ssh/config` for the registered SSH remotes.
     *
     * Each block names one host and pins both the key and the known-hosts file, so an
     * `ssh://` clone from that host uses exactly that material and never falls back to
     * an agent key or to trusting an unknown host. Blocks are sorted for a stable file.
     */
    fun sshConfig(entries: List<SshHostEntry>): String = buildString {
        for (entry in entries.sortedBy { it.host }) {
            append("Host ").append(normalizeHost(entry.host)).append('\n')
            entry.user?.takeIf { it.isNotBlank() }?.let { append("  User ").append(it).append('\n') }
            entry.port?.takeIf { it != 22 }?.let { append("  Port ").append(it).append('\n') }
            append("  IdentityFile ").append(entry.keyPath).append('\n')
            append("  IdentitiesOnly yes\n")
            append("  BatchMode yes\n")
            append("  StrictHostKeyChecking yes\n")
            append("  UserKnownHostsFile ").append(entry.knownHostsPath).append('\n')
            append("  PasswordAuthentication no\n")
            append('\n')
        }
    }

    /**
     * The known-hosts file body for the saved SSH remotes.
     *
     * Only lines the user supplied are accepted, and only when they look like a real
     * host key, so the file can never be filled from an untrusted scan.
     */
    fun knownHostsBody(auths: List<GitRemoteAuth>): String = buildString {
        for (auth in auths.sortedBy { it.profile.host }) {
            if (auth.profile.scheme != GitScheme.SSH) continue
            val host = normalizeHost(auth.profile.host)
            if (host.isEmpty()) continue
            for (line in auth.knownHosts.orEmpty().lines().map { it.trim() }) {
                if (line.isEmpty() || line.startsWith("#")) continue
                val parts = line.split(' ').filter { it.isNotEmpty() }
                if (parts.size < 3) continue
                if (parts[1] !in setOf("ssh-ed25519", "ssh-rsa", "ecdsa-sha2-nistp256")) continue
                if (parts[2].length < 32) continue
                // The host field written here is the configured one, never the pasted one.
                append(host).append(' ').append(parts.drop(1).joinToString(" ")).append('\n')
            }
        }
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
