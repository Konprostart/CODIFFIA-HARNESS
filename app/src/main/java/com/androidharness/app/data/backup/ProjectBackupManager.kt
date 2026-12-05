package com.androidharness.app.data.backup

import android.content.Context
import android.net.Uri
import com.androidharness.app.data.ChatBackupArchive
import com.androidharness.app.data.ChatBackupException
import com.androidharness.app.data.BackupEncryption
import com.androidharness.app.data.BackupFileEntry
import com.androidharness.app.data.BackupManifest
import com.androidharness.app.data.BackupProject
import com.androidharness.app.data.db.ProjectEntity
import com.androidharness.app.tools.SecretRedactor
import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Exports one project to an archive the user picks with SAF, and restores it into an
 * empty folder.
 *
 * The archive is the same container chat backups use, so a reader that understands v6
 * keeps working, and a project is just additional entries. Two rules drive everything:
 * nothing outside the project root is ever read, and nothing is written until every hash
 * in the archive has matched.
 */
class ProjectBackupManager(private val context: Context) {

    /** What the user chose to include. */
    data class ExportOptions(
        val includeGit: Boolean = true,
        /** Off by default: the reflog records who did what and when. */
        val includeGitLogs: Boolean = false,
        val includeCheckpoints: Boolean = true,
        val includeBuildOutput: Boolean = false,
        val includeChats: Boolean = false,
        /** Encrypt the archive with this password; null writes it in the clear. */
        val password: CharArray? = null,
    )

    /** Counted before writing, so the sheet can show the cost of the selection. */
    data class Scan(val files: Int, val bytes: Long, val denied: List<String>, val gitConfigSecrets: Int)

    /** What a restore would do, read before anything is written. */
    data class RestorePreview(
        val projectName: String?,
        val files: Int,
        val bytes: Long,
        val hasGit: Boolean,
        val verified: Boolean,
        val problem: String? = null,
    )

    data class ExportResult(val files: Int, val bytes: Long, val redacted: Int)

    suspend fun scan(project: ProjectEntity, fs: WorkspaceFs, options: ExportOptions): Scan =
        withContext(Dispatchers.IO) {
            val root = requireNotNull(fs.shellRoot) { "This project has no filesystem path to read." }
            var files = 0
            var bytes = 0L
            val denied = mutableListOf<String>()
            var secrets = 0
            for (node in fs.walk(".")) {
                if (!node.isFile) continue
                val rel = node.relPath.removePrefix("./")
                if (rel.isEmpty()) continue
                if (!include(rel, options)) continue
                val file = File(root, rel)
                if (!ProjectBackupPaths.inside(root, file)) { denied += rel; continue }
                if (ProjectBackupPaths.deniedFile(file)) { denied += rel; continue }
                if (rel == ".git/config") secrets += countSecrets(file)
                files++
                bytes += node.length
            }
            Scan(files, bytes, denied, secrets)
        }

    suspend fun export(project: ProjectEntity, fs: WorkspaceFs, uri: Uri, options: ExportOptions): ExportResult =
        withContext(Dispatchers.IO) {
            val root = requireNotNull(fs.shellRoot) { "This project has no filesystem path to read." }
            // Pass one hashes every file without writing anything, so the manifest can lead
            // the archive and a reader knows the expected digest before it sees the bytes.
            val planned = plan(root, fs, options)
            var redacted = planned.count { it.redacted }
            var written = 0L

            val stream = context.contentResolver.openOutputStream(uri, "wt")
                ?: context.contentResolver.openOutputStream(uri)
                ?: throw ChatBackupException("Could not open the file for writing")
            stream.use { sink ->
                val password = options.password?.takeIf { it.isNotEmpty() }
                if (password != null) {
                    BackupEncryption.encryptStream(sink, password) { plain -> written = writeArchive(plain, project, root, options, planned) }
                } else {
                    written = writeArchive(sink, project, root, options, planned)
                }
            }
            ExportResult(planned.size, written, redacted)
        }

    /** One file selected for export, with the digest computed in pass one. */
    private data class Planned(
        val path: String,
        val sha256: String,
        val bytes: Long,
        val redacted: Boolean,
    )

    private fun plan(root: File, fs: WorkspaceFs, options: ExportOptions): List<Planned> {
        val out = mutableListOf<Planned>()
        for (node in fs.walk(".")) {
            if (!node.isFile) continue
            val rel = node.relPath.removePrefix("./")
            if (rel.isEmpty() || !include(rel, options)) continue
            val file = File(root, rel)
            if (!ProjectBackupPaths.inside(root, file)) continue
            if (ProjectBackupPaths.deniedFile(file)) continue
            // A redacted copy is only ever made for the git config; that is the one file
            // whose archive bytes differ from what is on disk.
            val wasRedacted = rel == ".git/config" && SecretRedactor.redact(file.readText()) != file.readText()
            val payload = payloadFor(rel, file)
            out += Planned(rel, ArchiveIntegrity.hash(payload), payload.size.toLong(), wasRedacted)
        }
        return out
    }

    /** The bytes that go into the archive: a redacted copy of .git/config, the file otherwise. */
    private fun payloadFor(rel: String, file: File): ByteArray =
        if (rel == ".git/config") SecretRedactor.redact(file.readText()).toByteArray() else file.readBytes()

    private fun writeArchive(
        sink: java.io.OutputStream,
        project: ProjectEntity,
        root: File,
        options: ExportOptions,
        planned: List<Planned>,
    ): Long {
        val counter = CountingOutputStream(sink)
        ChatBackupArchive.Writer(counter).use { writer ->
            // The manifest is the first entry. Its own hash cannot live inside it, so the
            // per-file digests below are what a restore checks it against.
            writer.manifest(
                BackupManifest(
                    exportedAt = System.currentTimeMillis(),
                    project = BackupProject(
                        name = project.name,
                        fileCount = planned.size,
                        bytes = planned.sumOf { it.bytes },
                        sourcePath = root.absolutePath,
                        hasGit = options.includeGit && File(root, ".git").isDirectory,
                        hasGitLogs = options.includeGitLogs,
                        exportedAt = System.currentTimeMillis(),
                    ),
                    files = planned.map { BackupFileEntry(it.path, it.sha256, it.bytes) },
                ),
            )
            for (entry in planned) {
                val payload = payloadFor(entry.path, File(root, entry.path))
                writer.projectFile(entry.path, java.io.ByteArrayInputStream(payload))
            }
        }
        return counter.written
    }

    private class CountingOutputStream(private val inner: java.io.OutputStream) : java.io.OutputStream() {
        var written = 0L
            private set
        override fun write(b: Int) { inner.write(b); written++ }
        override fun write(b: ByteArray, off: Int, len: Int) { inner.write(b, off, len); written += len }
        override fun flush() = inner.flush()
        override fun close() = inner.close()
    }

    /** True when [rel] is part of the selected set. */
    private fun include(rel: String, options: ExportOptions): Boolean {
        val lowered = rel.lowercase()
        if (lowered.startsWith(".git/")) {
            if (!options.includeGit) return false
            if (lowered.startsWith(".git/logs/") && !options.includeGitLogs) return false
            return true
        }
        return !ProjectBackupPaths.skippedFolder(rel, options.includeBuildOutput)
    }

    private fun countSecrets(file: File): Int {
        val text = runCatching { file.readText() }.getOrDefault("")
        return if (SecretRedactor.redact(text) == text) 0 else 1
    }

    /**
     * Reads the whole archive and checks every hash before anything is written.
     * A blank or mismatched digest stops the restore; nothing is partially applied.
     */
    suspend fun verify(uri: Uri, password: CharArray? = null): RestorePreview = withContext(Dispatchers.IO) {
        openVerified(uri, password).preview
    }

    /**
     * Streams the archive once and checks every digest. Reading stops at the first mismatch,
     * and nothing is written: this is the whole point of verifying before restoring.
     */
    private fun openVerified(uri: Uri, password: CharArray?): Verified {
        val raw = context.contentResolver.openInputStream(uri)
            ?: return Verified(RestorePreview(null, 0, 0, false, false, "Could not open the archive"), null)
        val source = if (password != null && password.isNotEmpty()) {
            val piped = java.io.PipedInputStream()
            java.io.PipedOutputStream(piped).use { sink ->
                try { BackupEncryption.decryptStream(raw, password) { plain -> plain.copyTo(sink) } }
                catch (e: Exception) { return Verified(RestorePreview(null, 0, 0, false, false, e.message ?: "Wrong password"), null) }
                sink.close()
            }
            piped
        } else raw

        val zip = ZipInputStream(source.buffered(256 * 1024))
        val first = zip.nextEntry
            ?: return Verified(RestorePreview(null, 0, 0, false, false, "Not a backup file"), null)
        if (first.name != ChatBackupArchive.MANIFEST) {
            return Verified(RestorePreview(null, 0, 0, false, false, "Not a backup file"), null)
        }
        val manifestText = zip.readBytes()
        val manifest = runCatching {
            ChatBackupArchive.json.decodeFromString(BackupManifest.serializer(), String(manifestText))
        }.getOrElse {
            return Verified(RestorePreview(null, 0, 0, false, false, "Not a backup file"), null)
        }
        if (manifest.version > ChatBackupArchive.VERSION) {
            return Verified(RestorePreview(null, 0, 0, false, false, "This backup was written by a newer version of the app"), null)
        }
        val project = manifest.project
            ?: return Verified(RestorePreview(null, 0, 0, false, false, "This archive holds chats, not a project"), null)

        val expected = manifest.files.associateBy { it.path }
        val seen = mutableSetOf<String>()
        while (true) {
            val entry = zip.nextEntry ?: break
            if (entry.isDirectory || !entry.name.startsWith("files/")) continue
            val rel = entry.name.removePrefix("files/")
            val want = expected[rel]
                ?: return Verified(RestorePreview(project.name, project.fileCount, project.bytes, project.hasGit, false, "Unexpected file $rel"), null)
            val digest = ArchiveIntegrity.hash(zip)
            if (!ArchiveIntegrity.matches(want.sha256, digest)) {
                return Verified(RestorePreview(project.name, project.fileCount, project.bytes, project.hasGit, false, "File $rel does not match the archive"), null)
            }
            seen += rel
        }
        val missing = expected.keys - seen
        if (missing.isNotEmpty()) {
            return Verified(RestorePreview(project.name, project.fileCount, project.bytes, project.hasGit, false, "Missing file ${missing.first()}"), null)
        }
        return Verified(
            RestorePreview(project.name, manifest.files.size, manifest.files.sumOf { it.bytes }, project.hasGit, true),
            project,
        )
    }

    private data class Verified(val preview: RestorePreview, val project: BackupProject?)

    /**
     * Writes a verified archive into [target], which must be empty. Entries go to a staging
     * folder first and are moved in one step, so a failure leaves nothing half-written.
     */
    suspend fun restore(uri: Uri, target: File, password: CharArray? = null): Int = withContext(Dispatchers.IO) {
        val verified = openVerified(uri, password)
        if (!verified.preview.verified) throw ChatBackupException(verified.preview.problem ?: "The archive did not verify")
        require(target.isDirectory && (target.listFiles()?.isEmpty() ?: true)) {
            "Choose an empty folder. Restore never overwrites an existing project."
        }
        val staging = File(target, ".restore-${java.util.UUID.randomUUID()}")
        check(staging.mkdirs()) { "Could not create the restore folder" }
        var written = 0
        try {
            streamPlain(uri, password) { plain ->
                ZipInputStream(plain.buffered(256 * 1024)).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (entry.isDirectory || !entry.name.startsWith("files/")) continue
                        val rel = entry.name.removePrefix("files/")
                        if (!ChatBackupArchive.safeProjectPath(rel)) continue
                        val out = File(staging, rel)
                        check(ProjectBackupPaths.inside(staging, out)) { "Unsafe path in archive: $rel" }
                        out.parentFile?.mkdirs()
                        out.outputStream().use { zip.copyTo(it, 64 * 1024) }
                        written++
                    }
                }
            }
            // Move each top-level item into place; the folder was empty, so nothing is replaced.
            staging.listFiles().orEmpty().forEach { item ->
                val destination = File(target, item.name)
                check(!destination.exists()) { "Refusing to overwrite ${item.name}" }
                check(item.renameTo(destination)) { "Could not move ${item.name} into place" }
            }
            written
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw e
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    /** Streams the archive's plain bytes, decrypting when a password was given. */
    private fun streamPlain(uri: Uri, password: CharArray?, body: (java.io.InputStream) -> Unit) {
        val raw = context.contentResolver.openInputStream(uri)
            ?: throw ChatBackupException("Could not open the archive")
        raw.use { source ->
            if (password != null && password.isNotEmpty()) {
                BackupEncryption.decryptStream(source, password) { plain -> body(plain) }
            } else body(source)
        }
    }


}
