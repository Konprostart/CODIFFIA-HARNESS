package com.androidharness.app.tools

import com.androidharness.app.data.backup.ProjectBackupManager
import com.androidharness.app.data.db.ProjectEntity
import com.androidharness.app.workspace.WorkspaceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Lets the agent prepare, inspect and restore a project backup.
 *
 * Export is deliberately absent: choosing a destination goes through the system file picker,
 * which only the user can answer. The agent can plan a backup, check one, and restore into
 * an empty folder, all through the same approval path as every other modifying tool.
 */
class ProjectBackupTool(
    private val manager: () -> ProjectBackupManager?,
    private val projects: suspend () -> List<ProjectEntity>,
    private val fsFor: (ProjectEntity) -> com.androidharness.app.workspace.WorkspaceFs,
) : Tool {

    override val name = "project_backup"

    override val description =
        "Save, check or restore one project through the app's project backup. " +
            "action='plan' lists what a project backup would include, so the user can decide " +
            "what to keep; action='verify' reads an archive and checks every hash before " +
            "anything is written; action='restore' writes a verified archive into an EMPTY " +
            "folder and never overwrites an existing project. Writing the archive itself is " +
            "done from Settings, because the destination is chosen with the system file picker. " +
            "A project is identified by its name or id from the list."

    override val parametersSchema = Schema.obj(
        mapOf(
            "action" to Schema.string("plan | verify | restore (required)."),
            "project" to Schema.string("plan: the project name or id (default: the only project)."),
            "archive" to Schema.string("verify/restore: workspace path of the .harnessbackup file."),
            "target" to Schema.string("restore: workspace path of an EMPTY folder to restore into."),
        ),
        required = listOf("action"),
    )

    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: throw ToolFailure("Missing required argument: action")
        val backup = manager() ?: throw ToolFailure("Project backup is unavailable right now.")

        when (action) {
            "plan" -> {
                val all = projects()
                if (all.isEmpty()) throw ToolFailure("There are no projects to back up.")
                val wanted = args["project"]?.jsonPrimitive?.contentOrNull?.trim()
                val project = when {
                    wanted == null -> all.singleOrNull()
                        ?: throw ToolFailure("Several projects exist. Name one of: ${all.joinToString { it.name }}")
                    else -> all.firstOrNull { it.id == wanted || it.name.equals(wanted, ignoreCase = true) }
                        ?: throw ToolFailure("No project named '$wanted'.")
                }
                val scan = backup.scan(project, fsFor(project), ProjectBackupManager.ExportOptions())
                ToolResult(true, buildString {
                    append("Project '${project.name}': ${scan.files} files, ")
                    append("%.1f MB".format(scan.bytes / 1_048_576.0))
                    if (scan.gitConfigSecrets > 0) append("\nA token in the git config would be removed from the copy.")
                    if (scan.denied.isNotEmpty()) {
                        append("\nNot included (credentials or outside the project): ")
                        append(scan.denied.take(8).joinToString(", "))
                    }
                })
            }
            "verify" -> {
                val file = archiveFile(args, ctx)
                val preview = file.inputStream().use { backup.verify(it) }
                if (!preview.verified) throw ToolFailure(preview.problem ?: "The archive did not verify.")
                ToolResult(true, "Verified '${preview.projectName}': ${preview.files} files, ${preview.bytes} bytes.")
            }
            "restore" -> {
                val file = archiveFile(args, ctx)
                val root = ctx.workspace.shellRoot
                    ?: throw ToolFailure("This workspace has no filesystem path to restore into.")
                val rawTarget = args["target"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: throw ToolFailure("Missing required argument: target")
                val target = File(rawTarget).let { if (it.isAbsolute) it else File(root, rawTarget) }
                if (!target.isDirectory) throw ToolFailure("Target folder does not exist: $rawTarget")
                if (target.listFiles()?.isNotEmpty() == true) {
                    throw ToolFailure("Target must be empty. Restore never overwrites an existing project.")
                }
                val written = file.inputStream().use { backup.restore(it, target) }
                ToolResult(true, "Restored $written files into ${target.name}.")
            }
            else -> throw ToolFailure("Unknown action '$action' (use plan, verify or restore)")
        }
    }

    /** Resolves the archive file inside the workspace; nothing outside it is opened. */
    private fun archiveFile(args: JsonObject, ctx: ToolContext): File {
        val raw = args["archive"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: throw ToolFailure("Missing required argument: archive")
        val root = ctx.workspace.shellRoot
            ?: throw ToolFailure("This workspace has no filesystem path to read the archive from.")
        val file = File(raw).let { if (it.isAbsolute) it else File(root, raw) }
        if (!file.isFile) throw ToolFailure("Archive not found: $raw")
        if (!com.androidharness.app.data.backup.ProjectBackupPaths.inside(root, file)) {
            throw ToolFailure("The archive must be inside the workspace.")
        }
        return file
    }
}
