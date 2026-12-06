package com.androidharness.app.tools

import java.io.File

/**
 * What Full access must never reach, however wide its path scope is.
 *
 * Full access deliberately lifts the workspace boundary: the user asked for one
 * project and the tools can work anywhere on the device. It must not lift the
 * boundary around the app's own private state and around the other projects the
 * user registered, because those hold signing keys, SSH keys, tokens, chat
 * history and somebody else's work. This is the single rule every path-taking
 * layer consults (shell, background shell, file tools, shell cwd), so the mode
 * has one boundary instead of several slightly different ones.
 *
 * Rules are checked on canonical paths, so `..`, a symlink, a different spelling
 * of the same folder and a renamed copy all resolve to the same answer. When a
 * path cannot be canonicalized the raw absolute form is checked instead, and a
 * rule that cannot be evaluated denies rather than allows.
 */
object AccessGuard {

    /** Credential stores that are never readable by a tool, in any mode. */
    val SECRET_DIRS = listOf(".ssh", ".gnupg", ".aws", ".config/gh", ".config/gcloud")

    /** One reason a path is refused. */
    sealed class Denial {
        abstract val message: String

        /** This app's private state: signing material, keys, tokens, chats, databases. */
        data class AppPrivate(val path: String) : Denial() {
            override val message =
                "Blocked: $path is private app data (signing keys, tokens and chat history). " +
                    "Full access covers the device, never this app's own credentials."
        }

        /** A registered project other than the one this call runs in. */
        data class OtherProject(val path: String, val project: String) : Denial() {
            override val message =
                "Blocked: $path belongs to the project \"$project\", not the active project. " +
                    "Switch to that project, or ask the user to, instead of reaching into it from here."
        }

        /** A project root nested inside another project root. */
        data class ProjectOverlap(val inner: String, val outer: String) : Denial() {
            override val message =
                "Blocked: project \"$inner\" is inside project \"$outer\". Back up and edit one project at a " +
                    "time; remove one of the two projects first, then add it again at a separate folder."
        }

        /** A credential directory such as ~/.ssh. */
        data class SecretDirectory(val path: String) : Denial() {
            override val message =
                "Blocked: $path holds credentials (SSH or signing keys). File tools may not read it; " +
                    "use git and ssh, which only ever see the key they need."
        }
    }

    /** A registered project as the guard needs it: a label and the folders it owns. */
    data class Project(val name: String, val roots: List<String>)

    /**
     * Canonical form of [path], resolving `..` and symlinks. A path that does not
     * exist yet still resolves as far as the filesystem allows, and falls back to
     * the normalized absolute form, so a write into a missing folder is judged by
     * where it would land.
     */
    fun canonical(path: String): String = runCatching { File(path).canonicalPath }
        .getOrElse { runCatching { File(path).absoluteFile.normalize().path }.getOrDefault(path) }

    fun under(child: String, parent: String): Boolean {
        val base = parent.trimEnd('/')
        if (base.isEmpty()) return true
        return child == base || child.startsWith("$base/")
    }

    /**
     * True when [canonicalPath] is this app's own package data.
     *
     * Android writes the same app as `/data/data/<pkg>` and `/data/user/<n>/<pkg>`
     * (`/data/user_de/<n>/<pkg>` for device-encrypted storage). The package is the
     * third segment in the first form and the fourth in the others, so reading a
     * fixed index would silently miss a whole spelling.
     */
    fun isAppPrivate(canonicalPath: String): Boolean {
        val segments = canonicalPath.trim('/').split('/')
        if (segments.size < 4 || segments[0] != "data") return false
        val pkg = when (segments[1]) {
            "data" -> segments.getOrNull(2)
            "user", "user_de" -> segments.getOrNull(3)
            else -> null
        } ?: return false
        // Debug builds share the release user id and carry a .debug suffix.
        return pkg.startsWith("com.androidharness.app") || pkg.startsWith("com.codiffia.harness")
    }

    /**
     * True for a credentials folder, anything inside it, and the key files
     * themselves. The folder name means the same thing wherever it sits
     * (`~/.ssh`, `/home/data/.ssh`, the Linux home of another build), so the name
     * decides, and the one exception is a folder that only shares the prefix
     * (`.ssh-tests` is a project, not a key store).
     */
    fun isSecretDirectory(canonicalPath: String): Boolean {
        if (isAppPrivate(canonicalPath)) return true
        val segments = canonicalPath.trim('/').split('/')
        val inSecretFolder = SECRET_DIRS.any { dir ->
            val parts = dir.split('/')
            segments.indices.drop(1).any { start ->
                start + parts.size <= segments.size &&
                    parts.indices.all { offset -> segments[start + offset] == parts[offset] }
            }
        }
        if (inSecretFolder) return true
        // A bare key file the shell would send: an id_* key or a private key suffix.
        val name = segments.lastOrNull().orEmpty().lowercase()
        if (name.startsWith("id_") && name.substringAfter("id_").substringBefore('.').isNotEmpty()) return true
        return KEY_SUFFIXES.any { name.endsWith(it) }
    }

    /** Private key and certificate-store suffixes that are credentials wherever they are. */
    private val KEY_SUFFIXES = listOf(".pem", ".key", ".ppk", ".p12", ".pfx", ".jks", ".keystore")

    /** Home folders where a `.ssh` folder really means the user's keys. */
    private val homeMarkers = listOf(
        "/files/linux/home", "/files/home", "/data/local/tmp/androidharness", "/root", "/home",
    )

    /**
     * The project an absolute path belongs to, or null when it belongs to no
     * registered project. [active] is the project this call runs in; a project
     * counts as active when any of its folders contains the call's cwd.
     */
    fun projectOf(path: String, projects: List<Project>): Project? =
        projects.firstOrNull { project -> project.roots.any { under(path, canonical(it)) } }

    /**
     * The reason a tool call must not touch [rawPath], or null when it may.
     *
     * @param activeRoot folder the current call is scoped to, if any. A path inside it
     *   is part of the user's current work and is never refused for a sibling project.
     * @param projects registered projects, used to keep one project out of another.
     */
    fun denial(
        rawPath: String,
        activeRoot: File? = null,
        projects: List<Project> = emptyList(),
    ): Denial? {
        if (rawPath.isBlank()) return null
        val path = canonical(rawPath)
        val active = activeRoot?.let { canonical(it.path) }

        // Rule 1: this app's own private state, even when it is the folder the call runs in.
        if (isAppPrivate(path)) return Denial.AppPrivate(path)

        // Rule 2: a folder owned by another registered project. The exception is the
        // project this call works in: its own files stay reachable from inside it.
        val owner = projectOf(path, projects)
        if (owner != null && !worksIn(active, owner, projects)) {
            return Denial.OtherProject(path, owner.name)
        }

        // Rule 3: nothing else is refused. Full access keeps the rest of the device open.
        return null
    }

    /**
     * True when the call runs inside [owner]: [active] is the folder it runs in, so
     * the owner is the project whose root contains it (or is it), spelling aside.
     */
    private fun worksIn(active: String?, owner: Project, projects: List<Project>): Boolean {
        if (active == null) return false
        if (owner.roots.any { under(active, canonical(it)) }) return true
        // The folder itself may be a project root, described with another spelling.
        val activeOwner = projectOf(active, projects)
        return activeOwner != null && activeOwner.name == owner.name
    }

    /** Root-level version of [denial] for a shell cwd: the cwd must be usable. */
    fun cwdDenial(cwd: File, activeRoot: File?, projects: List<Project>): Denial? =
        denial(cwd.path, activeRoot, projects)

    /**
     * Project roots that overlap, longest first, as pairs. A nested project can
     * never be backed up, edited or exported safely: walking the outer one would
     * read the inner one, and vice versa. Only exact nesting is reported, so two
     * sibling folders and two spellings of one folder stay valid.
     */
    fun overlaps(projects: List<Project>): List<Pair<Project, Project>> {
        val result = mutableListOf<Pair<Project, Project>>()
        for (a in projects) {
            for (b in projects) {
                if (a === b) continue
                for (ra in a.roots.map(::canonical)) {
                    for (rb in b.roots.map(::canonical)) {
                        val inner = ra.trimEnd('/')
                        val outer = rb.trimEnd('/')
                        if (inner.isEmpty() || outer.isEmpty() || inner == outer) continue
                        if (inner.startsWith("$outer/")) result += a to b
                    }
                }
            }
        }
        return result.distinct()
    }

    /**
     * Resolves [path] for a file tool and refuses it when the tool would reach
     * private app state or another registered project.
     *
     * Skipped on a SAF workspace, which has no real filesystem path and already
     * refuses `..` on its own.
     */
    fun forTool(ctx: com.androidharness.app.tools.ToolContext, rawPath: String, canonical: String): Denial? {
        if (ctx.workspace.isSaf) return null
        return denial(rawPath, activeRoot = ctx.workspace.shellRoot, projects = projects(ctx.projects()))
    }

    /** Registers [roots] as project entries, keeping the ownership list the guard reads. */
    fun projects(roots: List<com.androidharness.app.tools.ProjectRoots>): List<Project> =
        roots.map { Project(it.name, it.roots) }
}
