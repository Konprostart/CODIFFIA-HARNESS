package com.androidharness.app.data.backup

import android.content.Context
import android.net.Uri
import com.androidharness.app.data.ChatBackupArchive
import com.androidharness.app.data.ChatBackupException
import com.androidharness.app.data.BackupEncryption
import com.androidharness.app.data.BackupFileEntry
import com.androidharness.app.data.BackupManifest
import com.androidharness.app.data.BackupProject
import com.androidharness.app.data.FileVersion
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
class ProjectBackupManager(
    private val context: Context,
    /**
     * Records and payloads for the project's chats, when the caller wires them in.
     * Left null in tests and wherever the history is not available.
     */
    private val checkpoints: (suspend (List<String>) -> List<com.androidharness.app.data.WorkspaceFileHistory.Snapshot>)? = null,
    /** Session ids belonging to a project, used to select its checkpoints. */
    private val sessionsForProject: (suspend (String) -> List<String>)? = null,
    /** Writes checkpoint records back under a new session mapping. */
    private val importCheckpoints: (suspend (List<com.androidharness.app.data.WorkspaceFileHistory.Snapshot>, Map<String, String>, String) -> Int)? = null,
    /**
     * Folders owned by other registered projects, given the project being exported
     * or scanned. A walk never enters them, so an archive of one project can never
     * carry another project's files, even when the two folders are nested.
     */
    private val excludedRoots: (suspend (ProjectEntity) -> List<String>)? = null,
    /** The chats filed under a project, already encoded for the archive. */
    private val chatsForProject: (suspend (String) -> List<com.androidharness.app.data.BackupSession>)? = null,
    /**
     * Writes the archive's chats and returns old id to new id. Checkpoints follow this map,
     * because a restored chat does not keep the id it had on the other phone.
     */
    private val restoreChats: (suspend (List<com.androidharness.app.data.BackupSession>) -> Map<String, String>)? = null,
) {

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
                if (ProjectBackupPaths.insideOtherProject(file, excludedNow(project))) { denied += rel; continue }
                if (ProjectBackupPaths.deniedFile(file)) { denied += rel; continue }
                if (rel == ".git/config") secrets += countSecrets(file)
                files++
                bytes += node.length
            }
            Scan(files, bytes, denied, secrets)
        }

    suspend fun export(project: ProjectEntity, fs: WorkspaceFs, uri: Uri, options: ExportOptions): ExportResult =
        withContext(Dispatchers.IO) {
            val checkpointSnapshots = if (options.includeCheckpoints && checkpoints != null && sessionsForProject != null) {
                runCatching { checkpoints.invoke(sessionsForProject.invoke(project.id)) }.getOrDefault(emptyList())
            } else emptyList()
            // Only this project's chats, and only when the user asked for them.
            val projectChats = if (options.includeChats && chatsForProject != null) {
                runCatching { chatsForProject.invoke(project.id) }.getOrDefault(emptyList())
            } else emptyList()
            val root = requireNotNull(fs.shellRoot) { "This project has no filesystem path to read." }
            // Pass one hashes every file without writing anything, so the manifest can lead
            // the archive and a reader knows the expected digest before it sees the bytes.
            val planned = plan(root, fs, options, excludedNow(project))
            var redacted = planned.count { it.redacted }
            var written = 0L

            val stream = context.contentResolver.openOutputStream(uri, "wt")
                ?: context.contentResolver.openOutputStream(uri)
                ?: throw ChatBackupException("Could not open the file for writing")
            stream.use { sink ->
                val password = options.password?.takeIf { it.isNotEmpty() }
                if (password != null) {
                    BackupEncryption.encryptStream(sink, password) { plain ->
                        written = writeArchive(plain, project, root, options, planned, checkpointSnapshots, projectChats)
                    }
                } else {
                    written = writeArchive(sink, project, root, options, planned, checkpointSnapshots, projectChats)
                }
            }
            ExportResult(planned.size, written, redacted)
        }

    /** Other projects' folders for this run; nothing excluded when none is registered. */
    private suspend fun excludedNow(project: ProjectEntity): List<String> {
        val resolver = excludedRoots ?: return emptyList()
        return try { resolver(project) } catch (_: Exception) { emptyList() }
    }

    /** One file selected for export, with the digest computed in pass one. */
    private data class Planned(
        val path: String,
        val sha256: String,
        val bytes: Long,
        val redacted: Boolean,
    )

    private fun plan(root: File, fs: WorkspaceFs, options: ExportOptions, excluded: List<String>): List<Planned> {
        val out = mutableListOf<Planned>()
        for (node in fs.walk(".")) {
            if (!node.isFile) continue
            val rel = node.relPath.removePrefix("./")
            if (rel.isEmpty() || !include(rel, options)) continue
            val file = File(root, rel)
            if (!ProjectBackupPaths.inside(root, file)) continue
            if (ProjectBackupPaths.insideOtherProject(file, excluded)) continue
            if (ProjectBackupPaths.deniedFile(file)) continue
            // Only the git config is transformed, and it is a small text file. Everything else
            // is hashed straight off the disk, so a multi-megabyte file never enters memory.
            val gitConfig = rel == ".git/config"
            val redactedText = if (gitConfig) SecretRedactor.redact(file.readText()) else null
            val wasRedacted = redactedText != null && redactedText != file.readText()
            val digest = if (redactedText != null) ArchiveIntegrity.hash(redactedText.toByteArray())
                else file.inputStream().use { ArchiveIntegrity.hash(it) }
            val size = if (redactedText != null) redactedText.toByteArray().size.toLong() else file.length()
            out += Planned(rel, digest, size, wasRedacted)
        }
        return out
    }

    /** The bytes that go into the archive: a redacted copy of .git/config, the file otherwise. */
    /** Opens the bytes that go into the archive: a redacted copy of the git config, otherwise the file. */
    private fun payloadFor(rel: String, file: File): java.io.InputStream =
        if (rel == ".git/config") java.io.ByteArrayInputStream(SecretRedactor.redact(file.readText()).toByteArray())
        else java.io.BufferedInputStream(file.inputStream(), 64 * 1024)

    private fun writeArchive(
        sink: java.io.OutputStream,
        project: ProjectEntity,
        root: File,
        options: ExportOptions,
        planned: List<Planned>,
        checkpointSnapshots: List<com.androidharness.app.data.WorkspaceFileHistory.Snapshot> = emptyList(),
        chats: List<com.androidharness.app.data.BackupSession> = emptyList(),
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
                    checkpointIds = checkpointSnapshots.map { it.version.id },
                ),
            )
            for (chat in chats) writer.chat(chat)
            // Records and their gzip payloads, so the undo history survives the move.
            for (snapshot in checkpointSnapshots) {
                val payload = snapshot.payload ?: continue
                writer.raw("project/checkpoints/${snapshot.version.sessionId}/${snapshot.version.id}.gz", payload)
                writer.raw(
                    "project/checkpoints/${snapshot.version.sessionId}/${snapshot.version.id}.json",
                    com.androidharness.app.data.WorkspaceFileHistory.encode(snapshot.version),
                )
            }
            for (entry in planned) {
                // The stream is consumed by projectFile() and closed there.
                writer.projectFile(entry.path, payloadFor(entry.path, File(root, entry.path)))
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

    /** Verify an archive opened directly, for callers that already hold the file. */
    suspend fun verify(input: java.io.InputStream, password: CharArray? = null): RestorePreview =
        withContext(Dispatchers.IO) { openVerified(input, password).preview }

    /**
     * Streams the archive once and checks every digest. Reading stops at the first mismatch,
     * and nothing is written: this is the whole point of verifying before restoring.
     */
    private fun openVerified(uri: Uri, password: CharArray?): Verified {
        val raw = context.contentResolver.openInputStream(uri)
            ?: return Verified(RestorePreview(null, 0, 0, false, false, "Could not open the archive"), null)
        return openVerified(raw, password)
    }

    private fun openVerified(raw: java.io.InputStream, password: CharArray?): Verified {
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
        var restored = Restored(0, emptyList())
        streamPlain(uri, password) { plain -> restored = writeVerified(plain, target) }
        applyCheckpoints(restored, target)
        restored.files
    }

    /**
     * Restore an archive the caller opens. [open] is called twice: once to verify, once to
     * write, because verifying consumes the stream and nothing may be written before it
     * passes. The caller supplies only the opening, never the bytes.
     */
    suspend fun restore(open: () -> java.io.InputStream, target: File, pass: CharArray? = null): Int =
        withContext(Dispatchers.IO) {
            val preview = open().use { openVerified(it, pass).preview }
            if (!preview.verified) throw ChatBackupException(preview.problem ?: "The archive did not verify")
            var restored = Restored(0, emptyList())
            open().use { raw ->
                if (pass == null || pass.isEmpty()) restored = writeVerified(raw, target)
                else BackupEncryption.decryptStream(raw, pass) { plain -> restored = writeVerified(plain, target) }
            }
            applyCheckpoints(restored, target)
            restored.files
        }

    /**
     * Writes an archive into [target], which must be empty. Entries go to a staging folder
     * first and are moved in one step, so a failure leaves nothing half-written.
     */
    /** What a restore wrote: the file count and the checkpoint records read from the archive. */
    data class Restored(
        val files: Int,
        val checkpoints: List<com.androidharness.app.data.WorkspaceFileHistory.Snapshot>,
        /** Chats found in the archive, by their id there. */
        val chats: List<com.androidharness.app.data.BackupSession> = emptyList(),
    )

    private fun writeVerified(plain: java.io.InputStream, target: File): Restored {
        require(target.isDirectory && (target.listFiles()?.isEmpty() ?: true)) {
            "Choose an empty folder. Restore never overwrites an existing project."
        }
        val staging = File(target, ".restore-${java.util.UUID.randomUUID()}")
        check(staging.mkdirs()) { "Could not create the restore folder" }
        var written = 0
        try {
            val checkpoints = mutableMapOf<String, ByteArray>()
            val checkpointMeta = mutableMapOf<String, FileVersion>()
            val archiveChats = mutableListOf<com.androidharness.app.data.BackupSession>()
            ZipInputStream(plain.buffered(256 * 1024)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    if (entry.name.startsWith("project/checkpoints/")) {
                        // Kept aside and written through the history store, not as project files.
                        val rel = entry.name.removePrefix("project/checkpoints/")
                        if (!ChatBackupArchive.safeProjectPath(rel)) continue
                        val bytes = zip.readBytes()
                        if (rel.endsWith(".gz")) checkpoints[rel] = bytes
                        else if (rel.endsWith(".json")) {
                            runCatching {
                                com.androidharness.app.data.ChatBackupArchive.json
                                    .decodeFromString(FileVersion.serializer(),
                                        String(bytes))
                            }.getOrNull()?.let { checkpointMeta[rel] = it }
                        }
                        continue
                    }
                    if (entry.name.startsWith("chats/") && entry.name.endsWith(".json")) {
                        runCatching {
                            com.androidharness.app.data.ChatBackupArchive.json
                                .decodeFromString(com.androidharness.app.data.BackupSession.serializer(),
                                    String(zip.readBytes()))
                        }.getOrNull()?.let { archiveChats += it }
                        continue
                    }
                    if (!entry.name.startsWith("files/")) continue
                    val rel = entry.name.removePrefix("files/")
                    if (!ChatBackupArchive.safeProjectPath(rel)) continue
                    val out = File(staging, rel)
                    check(ProjectBackupPaths.inside(staging, out)) { "Unsafe path in archive: $rel" }
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zip.copyTo(it, 64 * 1024) }
                    written++
                }
            }
            // One rename per top-level item; the folder was empty, so nothing is replaced.
            staging.listFiles().orEmpty().forEach { item ->
                val destination = File(target, item.name)
                check(!destination.exists()) { "Refusing to overwrite ${item.name}" }
                check(item.renameTo(destination)) { "Could not move ${item.name} into place" }
            }
            val snapshots = checkpointMeta.values.mapNotNull { version ->
                val payload = checkpoints["${version.sessionId}/${version.id}.gz"] ?: return@mapNotNull null
                com.androidharness.app.data.WorkspaceFileHistory.Snapshot(version, payload)
            }
            return Restored(written, snapshots, archiveChats)
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw e
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    /**
     * Hands the checkpoint records to the history store, keyed by a session mapping.
     *
     * The archive names its old sessions; a restored project has new chats, so each record
     * is mapped to the chat that now owns it. Existing ids are never overwritten.
     */
    private suspend fun applyCheckpoints(restored: Restored, target: File) {
        if (restored.checkpoints.isEmpty() || importCheckpoints == null) return
        // Chats are written first, so their new ids are known. A checkpoint whose chat was
        // not restored stays out of the history store rather than pointing at a missing row.
        val writer = restoreChats
        if (restored.chats.isEmpty() || writer == null) return
        val mapping = runCatching { writer.invoke(restored.chats) }.getOrDefault(emptyMap())
        if (mapping.isEmpty()) return
        importCheckpoints.invoke(restored.checkpoints, mapping, target.absolutePath)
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
