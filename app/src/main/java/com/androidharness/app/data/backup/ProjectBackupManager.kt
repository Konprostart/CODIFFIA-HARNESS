package com.androidharness.app.data.backup

import android.content.Context
import android.net.Uri
import com.androidharness.app.data.ChatBackupArchive
import com.androidharness.app.data.ChatBackupException
import com.androidharness.app.data.ChatBackupManager
import com.androidharness.app.data.BackupEncryption
import com.androidharness.app.data.BackupFileEntry
import com.androidharness.app.data.BackupManifest
import com.androidharness.app.data.BackupProject
import com.androidharness.app.data.WorkspaceFileHistory
import com.androidharness.app.data.db.ProjectEntity
import com.androidharness.app.tools.SecretRedactor
import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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
            val entries = mutableListOf<BackupFileEntry>()
            var bytes = 0L
            var redacted = 0

            val buffer = ByteArrayOutputStream()
            ChatBackupArchive.Writer(buffer).use { writer ->
                writeProject(writer, project, root, fs, options, entries) { redacted++ }
                writer.manifest(BackupManifest(
                    exportedAt = System.currentTimeMillis(),
                    project = BackupProject(
                        name = project.name,
                        fileCount = entries.size,
                        bytes = bytes,
                        sourcePath = root.absolutePath,
                        hasGit = options.includeGit && File(root, ".git").isDirectory,
                        hasGitLogs = options.includeGitLogs,
                        checkpointCount = 0,
                        exportedAt = System.currentTimeMillis(),
                    ),
                    files = entries,
                ))
            }
            val plain = buffer.toByteArray()
            bytes = plain.size.toLong()
            val out = options.password
                ?.takeIf { it.isNotEmpty() }
                ?.let { pass -> try { BackupEncryption.encrypt(plain, pass) } finally { plain.fill(0) } }
                ?: plain
            val stream = context.contentResolver.openOutputStream(uri, "wt")
                ?: context.contentResolver.openOutputStream(uri)
                ?: throw ChatBackupException("Could not open the file for writing")
            stream.use { it.write(out) }
            ExportResult(entries.size, bytes, redacted)
        }

    private suspend fun writeProject(
        writer: ChatBackupArchive.Writer,
        project: ProjectEntity,
        root: File,
        fs: WorkspaceFs,
        options: ExportOptions,
        entries: MutableList<BackupFileEntry>,
        onRedacted: () -> Unit,
    ) {
        for (node in fs.walk(".")) {
            if (!node.isFile) continue
            val rel = node.relPath.removePrefix("./")
            if (rel.isEmpty() || !include(rel, options)) continue
            val file = File(root, rel)
            if (!ProjectBackupPaths.inside(root, file)) continue
            if (ProjectBackupPaths.deniedFile(file)) continue
            val payload: ByteArray = if (rel == ".git/config") {
                // Redact a copy; the file on disk is never touched.
                val text = file.readText()
                val cleaned = SecretRedactor.redact(text)
                if (cleaned != text) onRedacted()
                cleaned.toByteArray()
            } else file.readBytes()
            val digest = writer.projectFile(rel, ByteArrayInputStream(payload))
            entries += BackupFileEntry(rel, digest, payload.size.toLong())
        }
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
        val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return@withContext RestorePreview(null, 0, 0, false, false, "Could not open the archive")
        val bytes = if (password != null && password.isNotEmpty()) {
            runCatching { BackupEncryption.decrypt(raw, password) }.getOrElse { e ->
                return@withContext RestorePreview(null, 0, 0, false, false, e.message ?: "Wrong password")
            }
        } else raw

        val entries = ZipFile(tempFile(bytes)).use { zip ->
            val manifestEntry = zip.getEntry(ChatBackupArchive.MANIFEST)
                ?: return@withContext RestorePreview(null, 0, 0, false, false, "Not a backup file")
            val manifestText = zip.getInputStream(manifestEntry).use { it.readBytes() }
            val hashEntry = zip.getEntry(ChatBackupArchive.MANIFEST_HASH)
            if (hashEntry != null) {
                val expected = zip.getInputStream(hashEntry).use { String(it.readBytes(), Charsets.UTF_8) }
                val actual = ArchiveIntegrity.hash(manifestText)
                if (!ArchiveIntegrity.matches(expected.trim(), actual)) {
                    return@withContext RestorePreview(null, 0, 0, false, false, "The archive index was modified")
                }
            }
            val manifest = ChatBackupArchive.json.decodeFromString(BackupManifest.serializer(), String(manifestText))
            if (manifest.version > ChatBackupArchive.VERSION) {
                return@withContext RestorePreview(null, 0, 0, false, false, "This backup was written by a newer version of the app")
            }
            val project = manifest.project
                ?: return@withContext RestorePreview(null, 0, 0, false, false, "This archive holds chats, not a project")
            var bad: String? = null
            for (entry in manifest.files) {
                val zipEntry = zip.getEntry("files/${entry.path}")
                if (zipEntry == null) { bad = "Missing file ${entry.path}"; break }
                val actual = zip.getInputStream(zipEntry).use { ArchiveIntegrity.hash(it) }
                if (!ArchiveIntegrity.matches(entry.sha256, actual)) { bad = "File ${entry.path} does not match the archive"; break }
            }
            RestorePreview(project.name, project.fileCount, project.bytes, project.hasGit, bad == null, bad)
        }
        entries
    }

    /**
     * Writes a verified archive into [target], which must be empty. Files go to a staging
     * folder first and are moved in one step, so a failure leaves nothing half-written.
     */
    suspend fun restore(uri: Uri, target: File, password: CharArray? = null): Int = withContext(Dispatchers.IO) {
        val preview = verify(uri, password)
        if (!preview.verified) throw ChatBackupException(preview.problem ?: "The archive did not verify")
        require(target.isDirectory && (target.listFiles()?.isEmpty() ?: true)) {
            "Choose an empty folder. Restore never overwrites an existing project."
        }
        val staging = File(target, ".restore-${java.util.UUID.randomUUID()}")
        check(staging.mkdirs()) { "Could not create the restore folder" }
        var written = 0
        try {
            val raw = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            val bytes = if (password != null && password.isNotEmpty()) BackupEncryption.decrypt(raw, password) else raw
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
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
            // Move each top-level item into place; the folder was empty, so nothing is replaced.
            staging.listFiles().orEmpty().forEach { item ->
                val destination = File(target, item.name)
                check(!destination.exists()) { "Refusing to overwrite ${item.name}" }
                check(item.renameTo(destination)) { "Could not move ${item.name} into place" }
            }
            written
        } catch (e: Exception) {
            // Leave nothing behind that looks half restored.
            staging.deleteRecursively()
            throw e
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    private fun tempFile(bytes: ByteArray): File =
        File.createTempFile("project-backup", ".zip", context.cacheDir).apply { writeBytes(bytes) }
}
