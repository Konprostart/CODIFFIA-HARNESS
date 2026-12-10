package com.androidharness.app.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.room.withTransaction
import com.androidharness.app.data.db.AppDatabase
import com.androidharness.app.data.db.ChatAnswerVersionEntity
import com.androidharness.app.data.db.MessageEntity
import com.androidharness.app.data.db.SavedAnswerEntity
import com.androidharness.app.data.db.SessionEntity
import com.androidharness.app.data.db.UsageEventEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlin.coroutines.coroutineContext

/**
 * Backs chats up to, and restores them from, SAF documents. Export streams one chat at a time
 * into a [ChatBackupArchive], so a phone with hundreds of long coding chats never holds more than
 * one of them in memory. Restore reads the same way and saves each chat in its own transaction.
 * Older single-file JSON backups still restore.
 */
class ChatBackupManager(
    private val db: AppDatabase,
    private val appContext: Context,
    private val workspace: com.androidharness.app.workspace.WorkspaceManager = com.androidharness.app.workspace.WorkspaceManager(appContext, db.dao()),
) {
    data class ExportOptions(
        val chatIds: Set<String>? = null,
        val memories: Boolean = true,
        val snippets: Boolean = true,
        val images: Boolean = true,
        val usage: Boolean = true,
    )
    data class ExportResult(val sessions: Int, val messages: Int, val memories: Int = 0, val snippets: Int = 0, val images: Int = 0)
    data class ImportResult(
        val sessions: Int,
        val messages: Int,
        val skipped: Int,
        val memories: Int = 0,
        val snippets: Int = 0,
        val images: Int = 0,
        val copies: Int = 0,
        /** Old session id to the id it was written under, for rows that point at a chat. */
        val sessionIds: Map<String, String> = emptyMap(),
    )

    private val dao get() = db.dao()
    private val imagesDir get() = File(appContext.filesDir, "images")

    /** Every chat, newest first, with message totals for the picker. */
    suspend fun chatsForExport(): List<BackupChatInfo> = withContext(Dispatchers.IO) {
        val counts = dao.messageCounts().associate { it.sessionId to it.count }
        dao.allSessions().map { it.info(counts[it.id] ?: 0) }.sortedByDescending { it.updatedAt }
    }

    suspend fun exportTo(
        uri: Uri,
        options: ExportOptions = ExportOptions(),
        password: CharArray? = null,
        onProgress: (BackupProgress) -> Unit = {},
    ): ExportResult = withContext(Dispatchers.IO) {
        try {
            if (password == null || password.isEmpty()) write(uri, options, onProgress)
            else writeEncrypted(uri, options, password, onProgress)
        } catch (e: Throwable) {
            // A half-written backup looks restorable but is not, so never leave one behind.
            withContext(NonCancellable) {
                runCatching { DocumentsContract.deleteDocument(appContext.contentResolver, uri) }
            }
            if (e is OutOfMemoryError) {
                throw ChatBackupException("This phone ran out of memory. Try backing up fewer chats at a time.")
            }
            throw e
        }
    }

    private suspend fun write(uri: Uri, options: ExportOptions, onProgress: (BackupProgress) -> Unit): ExportResult {
        val out = runCatching { appContext.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: appContext.contentResolver.openOutputStream(uri)
            ?: throw ChatBackupException("Could not open the file for writing")
        return archiveTo(out, options, onProgress)
    }

    /**
     * Builds the same archive in memory and writes it AES-GCM encrypted with [password].
     * The archive stays well under BackupEncryption.MAX_BYTES because the caller only
     * offers encryption for backups without images; a larger archive is refused rather
     * than written unencrypted by surprise.
     */
    private suspend fun writeEncrypted(
        uri: Uri,
        options: ExportOptions,
        password: CharArray,
        onProgress: (BackupProgress) -> Unit,
    ): ExportResult {
        require(!options.images) { "Encrypted chat backups cannot include images." }
        val buffer = java.io.ByteArrayOutputStream(1 shl 20)
        val result = archiveTo(buffer, options, onProgress)
        val plain = buffer.toByteArray()
        val encrypted = try { BackupEncryption.encrypt(plain, password) } finally { plain.fill(0) }
        val out = runCatching { appContext.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: appContext.contentResolver.openOutputStream(uri)
            ?: throw ChatBackupException("Could not open the file for writing")
        out.use { it.write(encrypted) }
        return result
    }

    private suspend fun archiveTo(output: java.io.OutputStream, options: ExportOptions, onProgress: (BackupProgress) -> Unit): ExportResult {
        val counts = dao.messageCounts().associate { it.sessionId to it.count }
        val sessions = dao.allSessions().filter { options.chatIds == null || it.id in options.chatIds }
        val memories = if (options.memories) dao.allMemories().toBackupMemories(dao.memoryFolders()) else emptyList()
        val snippets = if (options.snippets) dao.allSnippets().map { it.toBackupSnippet() } else emptyList()
        val manifest = BackupManifest(
            exportedAt = System.currentTimeMillis(),
            chats = sessions.map { it.info(counts[it.id] ?: 0) },
            workspaces = dao.projectsFlow().first().map { BackupWorkspace(it.id, it.name) },
            memories = memories.size,
            snippets = snippets.size,
            memoryProjects = memories.filter { it.scope == MemoryScope.PROJECT.name }
                .mapNotNull { it.projectId?.takeIf(String::isNotBlank) }.distinct(),
            workProjects = sessions.mapNotNull { it.workProjectId }.distinct().mapNotNull { dao.workProject(it) }
                .map { BackupWorkProject(it.id, it.name, it.selectionJson, it.createdAt, it.chatNamePattern, it.description) },
        )
        var messages = 0
        var images = 0
        ChatBackupArchive.Writer(output).use { archive ->
            archive.manifest(manifest)
            val wanted = LinkedHashSet<String>()
            sessions.forEachIndexed { index, session ->
                coroutineContext.ensureActive()
                onProgress(BackupProgress(index, sessions.size, session.title))
                val rows = dao.messages(session.id)
                messages += rows.size
                if (options.images) rows.forEach { wanted += ChatBackupArchive.imageNames(it.imagesJson) }
                archive.chat(session.toBackup(
                    rows,
                    usage = if (options.usage) dao.usageEvents(session.id) else emptyList(),
                    versions = dao.answerVersionsFor(session.id),
                    saved = dao.savedAnswersFor(session.id),
                ))
            }
            onProgress(BackupProgress(sessions.size, sessions.size))
            if (memories.isNotEmpty()) archive.memories(memories)
            if (snippets.isNotEmpty()) archive.snippets(snippets)
            for (name in wanted) {
                coroutineContext.ensureActive()
                val file = File(imagesDir, name).takeIf { it.isFile } ?: continue
                file.inputStream().use { archive.image(name, original = false, it) }
                images++
                File(File(imagesDir, "originals"), name).takeIf { it.isFile }
                    ?.inputStream()?.use { archive.image(name, original = true, it) }
            }
        }
        return ExportResult(sessions.size, messages, memories.size, snippets.size, images)
    }

    suspend fun prepareImport(uri: Uri, password: CharArray? = null): ChatImportPreview = withContext(Dispatchers.IO) {
        val existing = dao.allSessionIds().toSet()
        val encrypted = isEncrypted(uri)
        // An encrypted backup is decrypted once into memory; plain files keep the streaming path.
        val source = { if (encrypted) openDecrypted(uri, password) else open(uri) }
        if (encrypted || isArchive(uri)) {
            val manifest = source().use { ChatBackupArchive.readManifest(it) }
            ChatImportPreview(uri, manifest.chats.map { ImportChat(it, it.id in existing) }, manifest.workspaces,
                manifest.exportedAt, manifest.memories, manifest.snippets, manifest.memoryProjects, workProjects = manifest.workProjects)
        } else {
            val file = source().use { ChatBackupCodec.decode(it) }
            ChatImportPreview(
                uri,
                file.sessions.map { ImportChat(it.info(), it.id in existing) },
                file.workspaces,
                file.exportedAt,
                file.memories.size,
                file.snippets.size,
                file.memories.filter { it.scope == MemoryScope.PROJECT.name }
                    .mapNotNull { it.projectId?.takeIf(String::isNotBlank) }.distinct(),
                legacy = true,
            )
        }
    }

    /** Workspaces the chosen chats (and their memories) point at that this phone does not have. */
    suspend fun missingWorkspaces(
        preview: ChatImportPreview,
        selected: Set<String>,
        policy: DuplicatePolicy,
        extras: Boolean,
    ): List<BackupWorkspace> = withContext(Dispatchers.IO) {
        val available = dao.projectsFlow().first().map { it.id }.toSet()
        val chats = preview.chats.filter { it.info.id in selected && (!it.exists || policy == DuplicatePolicy.KEEP_BOTH) }
        (chats.flatMap { ChatRestoreMapping.referenced(it.info.projectId, it.info.workspaceSelectionJson) } +
            if (extras) preview.memoryProjects else emptyList())
            .distinct().filterNot { it in available }
            .map { id ->
                BackupWorkspace(id, preview.workspaces.firstOrNull { it.id == id }?.name
                    ?: if (id == ChatRestoreMapping.UNASSIGNED) "Chats without a workspace" else
                        chats.firstOrNull { it.info.projectId == id }?.info?.title?.let { "Workspace for $it" } ?: "Restored workspace")
            }
    }

    /**
     * Writes already-decoded chats, for a project backup whose archive was read elsewhere.
     * Returns old id to the id each chat was written under, so related rows can follow it.
     */
    suspend fun importSessions(
        sessions: List<BackupSession>,
        workspaceMapping: Map<String, String> = emptyMap(),
        policy: DuplicatePolicy = DuplicatePolicy.SKIP,
        onProgress: (BackupProgress) -> Unit = {},
    ): Map<String, String> = withContext(Dispatchers.IO) {
        val written = linkedMapOf<String, String>()
        for (incoming in sessions) {
            val exists = db.dao().session(incoming.id) != null
            if (exists && policy == DuplicatePolicy.SKIP) { onProgress(BackupProgress(0, sessions.size, incoming.title)); continue }
            val remapped = ChatRestoreMapping.remap(if (exists) incoming.asCopy() else incoming, workspaceMapping)
            db.withTransaction {
                db.dao().insertSession(remapped.toEntity())
                remapped.messages.map { it.toEntity(remapped.id) }.takeIf { it.isNotEmpty() }
                    ?.chunked(500)?.forEach { db.dao().insertImportedMessages(it) }
            }
            written[incoming.id] = remapped.id
            onProgress(BackupProgress(written.size, sessions.size, incoming.title))
        }
        written.toMap()
    }

    suspend fun importPrepared(
        preview: ChatImportPreview,
        workspaceMapping: Map<String, String>,
        selected: Set<String> = preview.chats.map { it.info.id }.toSet(),
        policy: DuplicatePolicy = DuplicatePolicy.SKIP,
        extras: Boolean = true,
        password: CharArray? = null,
        onProgress: (BackupProgress) -> Unit = {},
    ): ImportResult = withContext(Dispatchers.IO) {
        require(missingWorkspaces(preview, selected, policy, extras).all { !workspaceMapping[it.id].isNullOrBlank() }) {
            "Choose a workspace for each restored project before importing."
        }
        val job = coroutineContext[Job]
        val total = preview.chats.count { it.info.id in selected }
        var done = 0
        var sessions = 0
        var messages = 0
        var skipped = 0
        var copies = 0
        var images = 0
        var memories = emptyList<BackupMemory>()
        var snippets = emptyList<BackupSnippet>()
        val wanted = HashSet<String>()
        val available = dao.projectsFlow().first().map { it.id }.toSet()
        val backupProjects = preview.workProjects.associateBy { it.id }

        /** The project a restored chat is filed under: the one already here, or rebuilt from the backup, or none. */
        suspend fun workProject(id: String): String? {
            if (dao.workProject(id) != null) return id
            val saved = backupProjects[id] ?: return null
            return runCatching {
                val selection = ChatRestoreMapping.remapSelection(saved.selectionJson, workspaceMapping)
                workspace.validateSelection(com.androidharness.app.workspace.ChatWorkspaceSelection.decode(selection))
                dao.insertWorkProject(com.androidharness.app.data.db.WorkProjectEntity(saved.id, saved.name.take(100), selection,
                    saved.createdAt, com.androidharness.app.core.ChatSeries.normalize(saved.chatNamePattern),
                    com.androidharness.app.core.ProjectBrief.normalize(saved.description)))
                id
            }.getOrNull()
        }

        /**
         * Restores one chat and reports the id it was written under, so callers that hold
         * related rows (checkpoints, in a project backup) can follow the chat to its new id.
         * Null means nothing was written: not selected, skipped as a duplicate, or cancelled.
         */
        val restoredIds = linkedMapOf<String, String>()

        suspend fun restoreChat(incoming: BackupSession): String? {
            job?.ensureActive()
            if (incoming.id !in selected) return null
            onProgress(BackupProgress(done, total, incoming.title))
            val exists = dao.session(incoming.id) != null
            if (exists && policy == DuplicatePolicy.SKIP) { skipped++; done++; return null }
            val remapped = ChatRestoreMapping.remap(if (exists) incoming.asCopy() else incoming, workspaceMapping)
            val session = remapped.copy(workProjectId = remapped.workProjectId?.let { workProject(it) })
            require(ChatRestoreMapping.referenced(session).all { it in available }) {
                "A chosen workspace is no longer available. Review the restored projects again."
            }
            session.workspaceSelectionJson?.let {
                workspace.validateSelection(com.androidharness.app.workspace.ChatWorkspaceSelection.decode(it))
            }
            db.withTransaction {
                dao.insertSession(session.toEntity())
                session.messages.map { it.toEntity(session.id) }.takeIf { it.isNotEmpty() }
                    ?.chunked(500)?.forEach { dao.insertImportedMessages(it) }
                session.usage.map { it.toEntity(session.id) }.takeIf { it.isNotEmpty() }?.let { dao.insertUsageEvents(it) }
                session.answerVersions.map { ChatAnswerVersionEntity(it.id, session.id, it.groupKey, it.messagesJson, it.createdAt) }
                    .takeIf { it.isNotEmpty() }?.let { dao.insertImportedAnswerVersions(it) }
                session.savedAnswers.map { SavedAnswerEntity(it.messageId, session.id, it.text, it.answeredAt, it.savedAt) }
                    .takeIf { it.isNotEmpty() }?.let { dao.insertImportedSavedAnswers(it) }
            }
            session.messages.forEach { wanted += ChatBackupArchive.imageNames(it.imagesJson) }
            sessions++
            messages += session.messages.size
            if (exists) copies++
            done++
            // A copy has a fresh id, an in-place restore keeps its own; either way the caller
            // follows the chat through this map rather than guessing.
            restoredIds[incoming.id] = session.id
            return session.id
        }

        val uri = preview.uri
        val encrypted = isEncrypted(uri)
        val source = { if (encrypted) openDecrypted(uri, password) else open(uri) }
        if (preview.legacy) {
            val file = source().use { ChatBackupCodec.decode(it) }
            file.sessions.forEach { restoreChat(it) }
            memories = file.memories
            snippets = file.snippets
        } else source().use { input ->
            ChatBackupArchive.read(input, object : ChatBackupArchive.Visitor {
                override suspend fun chat(session: BackupSession) { restoreChat(session) }
                override suspend fun memories(found: List<BackupMemory>) { memories = found }
                override suspend fun snippets(found: List<BackupSnippet>) { snippets = found }
                override suspend fun image(name: String, original: Boolean, input: InputStream) {
                    job?.ensureActive()
                    if (name !in wanted) return
                    val target = if (original) File(File(imagesDir, "originals"), name) else File(imagesDir, name)
                    if (target.exists()) return
                    target.parentFile?.mkdirs()
                    val temp = File(target.parentFile, ".restore-${UUID.randomUUID()}")
                    try {
                        temp.outputStream().use { input.copyTo(it, 64 * 1024) }
                        if (!temp.renameTo(target)) error("Could not save a restored image")
                        if (!original) images++
                    } finally { temp.delete() }
                }
            })
        }
        onProgress(BackupProgress(total, total))

        var restoredMemories = 0
        var restoredSnippets = 0
        if (extras && (memories.isNotEmpty() || snippets.isNotEmpty())) db.withTransaction {
            val memoryPlan = MemoryBackupMerge.plan(dao.allMemories(), memories) { id -> id?.let { workspaceMapping[it] ?: it } }
            val now = System.currentTimeMillis()
            val known = dao.memoryFolders().map { it.name } + dao.allMemories().mapNotNull { it.folder }
            MemoryBackupMerge.newFolders(memoryPlan, known, now).forEach { dao.insertMemoryFolder(it) }
            memoryPlan.forEach { dao.upsertMemory(MemoryBackupMerge.entity(it, now)) }
            restoredMemories = memoryPlan.size
            val snippetPlan = SnippetBackupMerge.plan(dao.allSnippets(), snippets)
            snippetPlan.forEach { dao.insertSnippet(SnippetBackupMerge.entity(it)) }
            restoredSnippets = snippetPlan.size
        }
        ImportResult(sessions, messages, skipped, restoredMemories, restoredSnippets, images, copies, restoredIds.toMap())
    }

    private fun open(uri: Uri): InputStream =
        appContext.contentResolver.openInputStream(uri) ?: throw ChatBackupException("Could not open the file")

    private companion object { val ENC_MAGIC = byteArrayOf(72, 65, 72, 66, 1) }

    /**
     * True when the file starts with the BackupEncryption magic instead of a ZIP header.
     * The magic stays private to BackupEncryption, so it is matched here as a byte prefix
     * rather than by widening that class.
     */
    fun isEncrypted(uri: Uri): Boolean = open(uri).use { input ->
        val header = ByteArray(ENC_MAGIC.size)
        var read = 0
        while (read < header.size) { val n = input.read(header, read, header.size - read); if (n < 0) break; read += n }
        read == header.size && header.contentEquals(ENC_MAGIC)
    }

    /** Decrypts an encrypted chat backup into an in-memory stream the archive reader accepts. */
    private fun openDecrypted(uri: Uri, password: CharArray?): InputStream {
        requireNotNull(password) { "This backup is encrypted. Enter its password." }
        val bytes = open(uri).use { it.readBytes() }
        val plain = BackupEncryption.decrypt(bytes, password)
        return java.io.ByteArrayInputStream(plain)
    }

    private fun isArchive(uri: Uri): Boolean = open(uri).use { input ->
        val header = ByteArray(4)
        var read = 0
        while (read < 4) { val n = input.read(header, read, 4 - read); if (n < 0) break; read += n }
        ChatBackupArchive.isArchive(header.copyOf(read))
    }
}

internal fun SessionEntity.info(messages: Int) = BackupChatInfo(id, title, createdAt, updatedAt, messages, projectId, workspaceSelectionJson)

internal fun BackupSession.info() = BackupChatInfo(id, title, createdAt, updatedAt, messages.size, projectId, workspaceSelectionJson)

/** A second copy beside a chat already on this phone: fresh ids, so nothing collides or overwrites. */
/**
 * How a restored chat gets its id: kept when nothing is in the way, a fresh copy when a row
 * with that id already exists and the policy allows a duplicate, and nothing at all when the
 * policy says skip.
 *
 * Split out of the Room loop so the rule can be tested without a database.
 */
internal object ChatRestoreIds {
    sealed interface Decision {
        data class Write(val id: String) : Decision
        data object Skip : Decision
    }

    fun decide(incomingId: String, exists: Boolean, policy: DuplicatePolicy): Decision = when {
        !exists -> Decision.Write(incomingId)
        policy == DuplicatePolicy.SKIP -> Decision.Skip
        else -> Decision.Write(java.util.UUID.randomUUID().toString())
    }
}

internal fun BackupSession.asCopy(): BackupSession {
    val ids = messages.associate { it.id to UUID.randomUUID().toString() }
    return copy(
        id = UUID.randomUUID().toString(),
        title = "$title (copy)",
        messages = messages.map { it.copy(id = ids.getValue(it.id)) },
        // Versions embed whole message rows with the original ids, so a copy starts without them.
        answerVersions = emptyList(),
        savedAnswers = savedAnswers.mapNotNull { saved -> ids[saved.messageId]?.let { saved.copy(messageId = it) } },
    )
}

internal fun SessionEntity.toBackup(
    rows: List<MessageEntity>,
    usage: List<UsageEventEntity>,
    versions: List<ChatAnswerVersionEntity>,
    saved: List<SavedAnswerEntity>,
) = BackupSession(
    id = id,
    title = title,
    createdAt = createdAt,
    updatedAt = updatedAt,
    totalInputTokens = totalInputTokens,
    totalOutputTokens = totalOutputTokens,
    totalCachedTokens = totalCachedTokens,
    totalCacheWriteTokens = totalCacheWriteTokens,
    requestCount = requestCount,
    lastInputTokens = lastInputTokens,
    projectId = projectId,
    compactionSummary = compactionSummary,
    compactionBefore = compactionBefore,
    modelSelectionJson = modelSelectionJson,
    workspaceSelectionJson = workspaceSelectionJson,
    conversationJson = conversationJson,
    workProjectId = workProjectId,
    messages = rows.map { m ->
        BackupMessage(
            id = m.id,
            role = m.role,
            text = m.text,
            toolCallsJson = m.toolCallsJson,
            toolCallId = m.toolCallId,
            toolName = m.toolName,
            isError = m.isError,
            thinking = m.thinking,
            thinkingMs = m.thinkingMs,
            outputTokens = m.outputTokens,
            generationMs = m.generationMs,
            firstTokenMs = m.firstTokenMs,
            streamMs = m.streamMs,
            generationJson = m.generationJson,
            imagesJson = m.imagesJson,
            artifactJson = m.artifactJson,
            turnId = m.turnId,
            createdAt = m.createdAt,
        )
    },
    usage = usage.map {
        BackupUsage(it.providerName, it.model, it.inputTokens, it.outputTokens, it.cachedTokens, it.cacheWriteTokens,
            it.createdAt, it.turnId, it.cacheReported, it.inputPrice, it.cacheReadPrice, it.cacheWritePrice)
    },
    answerVersions = versions.map { BackupAnswerVersion(it.id, it.groupKey, it.messagesJson, it.createdAt) },
    savedAnswers = saved.map { BackupSavedAnswer(it.messageId, it.text, it.answeredAt, it.savedAt) },
)

private fun BackupSession.toEntity() = SessionEntity(
    id = id,
    title = title,
    createdAt = createdAt,
    updatedAt = updatedAt,
    totalInputTokens = totalInputTokens,
    totalOutputTokens = totalOutputTokens,
    totalCachedTokens = totalCachedTokens,
    totalCacheWriteTokens = totalCacheWriteTokens,
    requestCount = requestCount,
    lastInputTokens = lastInputTokens,
    projectId = projectId,
    compactionSummary = compactionSummary,
    compactionBefore = compactionBefore,
    modelSelectionJson = modelSelectionJson,
    workspaceSelectionJson = workspaceSelectionJson,
    conversationJson = conversationJson,
    workProjectId = workProjectId,
)

private fun BackupMessage.toEntity(sessionId: String) = MessageEntity(
    id = id,
    sessionId = sessionId,
    role = role,
    text = text,
    toolCallsJson = toolCallsJson,
    toolCallId = toolCallId,
    toolName = toolName,
    isError = isError,
    thinking = thinking,
    thinkingMs = thinkingMs,
    outputTokens = outputTokens,
    generationMs = generationMs,
    firstTokenMs = firstTokenMs,
    streamMs = streamMs,
    generationJson = generationJson,
    imagesJson = imagesJson,
    artifactJson = artifactJson,
    turnId = turnId,
    createdAt = createdAt,
)

private fun BackupUsage.toEntity(sessionId: String) = UsageEventEntity(
    sessionId = sessionId,
    providerName = providerName,
    model = model,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    cachedTokens = cachedTokens,
    cacheWriteTokens = cacheWriteTokens,
    createdAt = createdAt,
    turnId = turnId,
    cacheReported = cacheReported,
    inputPrice = inputPrice,
    cacheReadPrice = cacheReadPrice,
    cacheWritePrice = cacheWritePrice,
)
