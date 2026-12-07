package com.androidharness.app.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Audits the UI source of the open project and reports what can be proved about it.
 *
 * It reads through [ToolContext.workspace], so a project cannot be audited from outside
 * its own folder and an SSH workspace is read over its own connection. It never writes,
 * never fixes anything and never blocks a build: the agent reads the report and proposes
 * changes like it would for any other finding.
 *
 * Only UI files are read — `res/layout/*.xml` and `*.kt` — and the walk stays inside the
 * project root.
 */
class DesignAuditTool : Tool {
    override val name = "design_audit"
    override val description =
        "Check the UI source of this project for design defects that can be proved from the code, " +
            "then list what needs a person's judgement. Reads res/layout XML and Kotlin/Compose files " +
            "only; never modifies anything. Findings are separated into certain problems (a literal " +
            "colour, text below 11sp, a missing contentDescription), items worth reviewing (spacing off " +
            "the scale, literal strings) and taste. Use it after writing a screen and read the certainty " +
            "of each finding before reporting it to the user."

    override val parametersSchema = Schema.obj(
        mapOf(
            "path" to Schema.string("Subfolder to audit, default the whole project."),
            "certain_only" to Schema.string("Pass \"true\" to list only findings proved from the code."),
        ),
    )

    override val isReadOnly = true

    /** A project with thousands of UI files would take too long to walk for one answer. */
    private val maxFiles = 300

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val relative = args["path"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val certainOnly = args["certain_only"]?.jsonPrimitive?.booleanOrNull == true
            val root = if (relative.isEmpty() || relative == ".") ctx.workspace.resolve(".")
            else ctx.workspace.resolve(relative)
            if (!root.exists) throw ToolFailure("Path does not exist: $relative")

            val files = linkedMapOf<String, String>()
            var skipped = 0
            for (node in ctx.workspace.walk(if (relative.isEmpty()) "." else relative)) {
                if (!node.isFile) continue
                val rel = node.relPath.removePrefix("./")
                if (!isUiSource(rel)) continue
                if (files.size >= maxFiles) { skipped++; continue }
                val text = runCatching { node.readText() }.getOrNull() ?: continue
                files[rel] = text
            }
            if (files.isEmpty()) {
                return@withContext ToolResult(
                    true,
                    "No UI source was found under ${if (relative.isEmpty()) "the project" else relative}. " +
                        "design_audit reads res/layout/*.xml and *.kt; a project with no screens has nothing to check.",
                )
            }
            val report = DesignAudit.audit(files)
            val shown = if (certainOnly) DesignAudit.Report(report.certain) else report
            val body = DesignAudit.format(shown)
            val summary = buildString {
                append("Audited ").append(files.size).append(" UI file(s)")
                if (skipped > 0) append(" (").append(skipped).append(" more skipped, limit ").append(maxFiles).append(')')
                append(".\n\n").append(body)
                if (certainOnly) append("\n\nCertain findings only; run again without certain_only for the rest.")
            }
            ToolResult(true, summary.trimEnd())
        }

    /** Layout XML and Kotlin only: a resource file elsewhere has no screen in it. */
    private fun isUiSource(path: String): Boolean = when {
        path.endsWith(".kt") -> true
        path.endsWith(".xml") && path.contains("res/layout") -> true
        else -> false
    }
}
