package com.androidharness.app.git

import com.androidharness.app.data.env.GitHostKind
import com.androidharness.app.data.env.GitRemoteProfile
import com.androidharness.app.data.env.GitRemoteProfiles
import com.androidharness.app.data.env.GitScheme
import java.util.UUID

/** A new id for a profile that has never been saved. */
internal fun newGitRemoteId(): String = UUID.randomUUID().toString()

/** The same id rule, reachable from the tool layer without depending on the form. */
fun newGitServerId(): String = newGitRemoteId()

/**
 * What the Git server dialog edits, and the checks that decide whether it may be
 * saved.
 *
 * Kept apart from Compose so the behaviour a mistake would hurt (which field is
 * blank, whether a server name is duplicated, whether a token or a key is even
 * needed for this transport) can be tested without a device or a screen.
 */
data class GitRemoteFormState(
    /** Null while adding a new server; the edited profile's id otherwise. */
    val id: String? = null,
    val label: String = "",
    val kind: GitHostKind = GitHostKind.GITEA,
    val scheme: GitScheme = GitScheme.HTTPS,
    val host: String = "",
    val port: String = "",
    val username: String = "",
    val apiBase: String = "",
    val token: String = "",
    val privateKey: String = "",
    val knownHostKey: String = "",
    /** True when a token or key is already stored and the field was left empty on purpose. */
    val hasSavedSecret: Boolean = false,
) {
    val isNew: Boolean get() = id == null

    /** HTTPS asks for a token; SSH asks for a key and the host's fingerprint. */
    val needsToken: Boolean get() = scheme == GitScheme.HTTPS
    val needsKey: Boolean get() = scheme == GitScheme.SSH

    /** The profile this form would save, or null when a field is unusable. */
    fun toProfile(existingId: String? = null): GitRemoteProfile? {
        val reason = GitRemoteProfiles.invalidReason(
            GitRemoteProfile(
                id = id ?: existingId ?: newGitRemoteId(),
                label = label.trim(),
                kind = kind,
                scheme = scheme,
                host = GitRemoteProfiles.normalizeHost(host),
                port = port.trim().takeIf { it.isNotEmpty() }?.toIntOrNull(),
                username = username.trim().takeIf { it.isNotEmpty() },
                apiBase = apiBase.trim().takeIf { it.isNotEmpty() },
            ),
        )
        if (reason != null) return null
        if (port.isNotBlank() && port.trim().toIntOrNull() == null) return null
        return GitRemoteProfile(
            id = id ?: existingId ?: newGitRemoteId(),
            label = label.trim(),
            kind = kind,
            scheme = scheme,
            host = GitRemoteProfiles.normalizeHost(host),
            port = port.trim().takeIf { it.isNotEmpty() }?.toIntOrNull(),
            username = username.trim().takeIf { it.isNotEmpty() },
            apiBase = apiBase.trim().takeIf { it.isNotEmpty() },
        )
    }

    /** Builds the form from a saved server; secrets are never loaded back into it. */
    fun fromProfile(profile: GitRemoteProfile, hasToken: Boolean, hasKey: Boolean): GitRemoteFormState = copy(
        id = profile.id,
        label = profile.label,
        kind = profile.kind,
        scheme = profile.scheme,
        host = profile.host,
        port = profile.port?.toString().orEmpty(),
        username = profile.username.orEmpty(),
        apiBase = profile.apiBase.orEmpty(),
        token = "",
        privateKey = "",
        knownHostKey = "",
        hasSavedSecret = hasToken || hasKey,
    )
}

/**
 * The rules the screen enforces before it saves anything.
 *
 * Every message is a plain sentence the dialog shows next to the field, so a user
 * never has to guess which input was refused.
 */
object GitRemoteFormRules {

    /**
     * The reason the form cannot be saved yet, or null when it can.
     *
     * @param existing every saved server, so two server names cannot point at the
     *   same host in a way that makes later edits ambiguous.
     */
    fun validationError(form: GitRemoteFormState, existing: List<GitRemoteProfile>): String? {
        if (form.label.isBlank()) return "Give this server a name, for example Work Gitea."
        val profile = form.toProfile(form.id) ?: return "Check the address, port and user name."
        GitRemoteProfiles.invalidReason(profile)?.let { return it }

        // Only a brand new entry can collide: editing a server, even one that shares
        // its address with another saved server, is the way to fix that.
        if (form.isNew) {
            val sameHost = existing.filter {
                GitRemoteProfiles.normalizeHost(it.host) == GitRemoteProfiles.normalizeHost(form.host) &&
                    it.port == profile.port &&
                    it.scheme == form.scheme
            }
            if (sameHost.isNotEmpty()) {
                return "\"${sameHost.first().label}\" already uses this address. Edit that server instead."
            }
        }
        if (form.needsToken && form.token.isBlank() && !form.hasSavedSecret) {
            return "Paste an access token for this server."
        }
        if (form.needsKey) {
            if (form.privateKey.isBlank() && !form.hasSavedSecret) return "Paste the private key for this server."
            if (form.knownHostKey.isBlank()) {
                return "Add the server's host key fingerprint. It is never accepted unverified."
            }
            if (!validKnownHostKey(form.knownHostKey)) {
                return "The host key must be a line such as: ssh-ed25519 AAAAC3NzaC1lZDI1NTE5..."
            }
        }
        return null
    }

    /**
     * True for a host key line the user could have copied from `ssh-keyscan -t
     * ed25519 host` or from the server's own banner: an algorithm, then the base64
     * blob. Anything shorter or of an unknown type is refused rather than stored.
     */
    fun validKnownHostKey(line: String): Boolean {
        val parts = line.trim().split(' ').filter { it.isNotEmpty() }
        if (parts.size < 2) return false
        val type = parts[0]
        val blob = parts[1]
        if (type !in setOf("ssh-ed25519", "ssh-rsa", "ecdsa-sha2-nistp256")) return false
        if (blob.length < 32) return false
        return blob.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
    }

    /** Which secrets a save must write, from what the user typed. */
    data class SecretsToWrite(val token: String?, val privateKey: String?, val knownHosts: String?)

    /**
     * Turns the form into secret writes. An empty token field on an existing server
     * means "keep what is stored"; [clearToken] is the explicit way to remove it.
     */
    fun secretsToWrite(form: GitRemoteFormState, clearToken: Boolean = false, clearKey: Boolean = false): SecretsToWrite {
        val token = when {
            clearToken -> null
            form.needsToken && form.token.isNotBlank() -> form.token.trim()
            else -> null
        }
        val key = when {
            clearKey -> null
            form.needsKey && form.privateKey.isNotBlank() -> form.privateKey
            else -> null
        }
        val knownHosts = if (form.needsKey && form.knownHostKey.isNotBlank()) form.knownHostKey.trim() else null
        return SecretsToWrite(token, key, knownHosts)
    }
}
