package com.androidharness.app.data.backup

import java.io.File

/**
 * What a project backup may read.
 *
 * A project is a pointer at a folder the user picked, not a folder this app owns, so the
 * only safe rule is a containment check on canonical paths plus a hard deny list for the
 * files that hold credentials. Nothing outside the project root is ever read, which is
 * what keeps `~/.gitconfig` and every other project out of an archive.
 */
object ProjectBackupPaths {

    /** Folders excluded unless the user asks for them, matched at any depth. */
    val OPTIONAL: Set<String> = setOf("build", "dist", "target", "generated", "out")

    /** Never exported, whatever the user selects. */
    val DENIED_NAMES: Set<String> = setOf(
        ".env", ".env.local", "local.properties", "keystore.properties",
        "id_rsa", "id_ed25519", "id_ecdsa",
    )

    /** Never exported: extension-based credential stores. */
    val DENIED_EXTENSIONS: Set<String> = setOf("jks", "keystore", "p12", "pfx", "key", "pem")

    /** Directories `CodeFilePolicy` already skips for source counting; reused, not copied. */
    val ALWAYS_SKIPPED: Set<String> = setOf(
        ".git", ".gradle", "node_modules", "vendor", "__pycache__", ".venv", "venv", "pods", ".idea",
    )

    /**
     * True when [candidate] is inside [root] after resolving `..` and symlinks.
     * A sibling whose name shares a prefix (`/w/proj2` for `/w/proj`) is rejected.
     */
    fun inside(root: File, candidate: File): Boolean = runCatching {
        val base = root.canonicalFile.toPath()
        val target = candidate.canonicalFile.toPath()
        target.startsWith(base)
    }.getOrDefault(false)

    /**
     * True when [candidate] is inside one of [roots], which belong to other projects.
     * Compared on canonical paths, so a nested project is never read by the outer
     * project's backup and a symlinked path cannot fake its way in.
     */
    fun insideOtherProject(candidate: File, roots: Collection<String>): Boolean {
        if (roots.isEmpty()) return false
        val path = runCatching { candidate.canonicalPath }.getOrElse { candidate.absoluteFile.normalize().path }
        return roots.any { root ->
            val base = runCatching { File(root).canonicalPath }.getOrElse { File(root).absoluteFile.normalize().path }.trimEnd('/')
            base.isNotEmpty() && base != "/" && (path == base || path.startsWith("$base/"))
        }
    }

    /** True when the file itself must never be archived, whatever folder it is in. */
    fun deniedFile(file: File): Boolean {
        val name = file.name.lowercase()
        if (name in DENIED_NAMES) return true
        if (name == ".env" || name.startsWith(".env.")) return true
        val extension = name.substringAfterLast('.', "")
        return extension in DENIED_EXTENSIONS
    }

    /** True when a relative path's any segment is a folder that is skipped by default. */
    fun skippedFolder(relative: String, includeBuildOutput: Boolean): Boolean {
        val segments = relative.replace('\\', '/').split('/')
        for (segment in segments.dropLast(1)) {
            val lowered = segment.lowercase()
            if (lowered in ALWAYS_SKIPPED) return true
            if (!includeBuildOutput && lowered in OPTIONAL) return true
        }
        return false
    }
}
