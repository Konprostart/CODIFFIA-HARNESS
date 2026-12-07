package com.androidharness.app.tools

import com.androidharness.app.data.env.RemoteOpClassifier
import com.androidharness.app.data.env.RemoteOpKind
import com.androidharness.app.data.env.RemotePlan
import com.androidharness.app.data.env.RemoteProbe
import com.androidharness.app.data.env.RemoteProbeParser
import com.androidharness.app.data.env.RemoteStep
import com.androidharness.app.workspace.SshFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The server half of the agent: probe, run a read-only command, and run an approved
 * plan, always on the SSH server the active workspace is connected to.
 *
 * These tools never open their own connection and never take a host argument: the
 * server is whatever [SshFs] the call runs in, so a command cannot be addressed to a
 * different machine than the one the user is looking at. A local workspace refuses
 * them with a plain reason instead of silently running something on the phone.
 */
object RemoteServerTools {

    /** The SSH workspace of this call, or a refusal that says what to do instead. */
    fun sshWorkspace(ctx: ToolContext): SshFs = ctx.workspace as? SshFs
        ?: throw ToolFailure(
            "This project is not connected to an SSH server. Open the project and choose its SSH server, " +
                "or ask the user which server it should run on.",
        )

    /** Output cap for remote results, so one command cannot flood the transcript. */
    private const val MAX_OUTPUT = 24_000

    fun clamp(text: String): String =
        if (text.length <= MAX_OUTPUT) text
        else text.take(MAX_OUTPUT) + "\n[output cut at $MAX_OUTPUT characters; ask for a narrower command]"
}

/**
 * Read-only survey of the connected server: OS, resources, runtimes, services,
 * ports, containers, package managers and what is unsupported here.
 *
 * It runs [RemoteProbe.script], whose every command only reads, and it runs that for
 * the active project's server only. Nothing is installed and nothing changes.
 */
class ServerProbeTool : Tool {
    /** Hidden on a local workspace: there is no server to survey there. */
    override fun isAvailable(ctx: ToolContext): Boolean = ctx.workspace is SshFs

    override val name = "server_probe"
    override val description =
        "Survey the SSH server this project is connected to and report what it is: OS and kernel, CPU, memory, " +
            "disks, package managers, installed languages and tools, Docker and Compose, web servers, running " +
            "services, listening ports, containers, firewall state when readable, and the project folders. " +
            "Read-only: it installs nothing and changes nothing. Use it first, then propose a plan."

    override val parametersSchema = Schema.obj(
        mapOf("raw" to Schema.string("Pass \"true\" to also return the raw probe output.")),
    )

    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val fs = RemoteServerTools.sshWorkspace(ctx)
            val result = fs.run(RemoteProbe.script(), timeoutMs = 60_000, maxOutput = 200_000)
            if (result.exitCode != 0 && result.rawOutput.isBlank()) {
                throw ToolFailure("The probe did not run on this server: ${result.rawStderr.take(400)}")
            }
            val parsed = RemoteProbeParser.parseResult(result.rawOutput)
            if (!parsed.trustworthy) {
                // The probe is the only source of facts about a server; refuse to invent them.
                throw ToolFailure(
                    "The probe did not return machine output from ${fs.displayPath} (working folder ${fs.root}). " +
                        "Nothing about this server is confirmed. Check that the SSH account can start a login shell, " +
                        "then run server_probe again.\n\nFirst lines received: " +
                        result.rawOutput.take(300).ifBlank { "(empty)" },
                )
            }
            val report = RemoteProbeParser.report(result.rawOutput, parsed)
            val extra = if (args["raw"]?.jsonPrimitive?.booleanOrNull == true) {
                "\n\nRaw probe output:\n" + RemoteServerTools.clamp(result.rawOutput)
            } else ""
            ToolResult(
                true,
                "Server ${fs.displayPath} (working folder ${fs.root})\n\n" + report + extra,
            )
        }
}

/**
 * Runs one read-only command on the server.
 *
 * The kind is decided by [RemoteOpClassifier], not by the agent: a command that could
 * write, use sudo, or that the classifier does not recognize is refused here and has
 * to go through [server_apply_plan], where the user sees the exact command first.
 */
class ServerRunReadOnlyTool : Tool {
    /** Hidden on a local workspace: there is no server to survey there. */
    override fun isAvailable(ctx: ToolContext): Boolean = ctx.workspace is SshFs

    override val name = "server_run_read_only"
    override val description =
        "Run one READ-ONLY command on the SSH server of this project, for example 'systemctl status nginx', " +
            "'docker ps', 'tail -n 200 ~/app/log.txt' or 'ss -ltn'. The command is accepted only when it cannot " +
            "write, delete, install or use sudo; anything else is refused and must be proposed in a plan. " +
            "Use cwd to run inside the project folder."

    override val parametersSchema = Schema.obj(
        mapOf(
            "command" to Schema.string("A single read-only shell command."),
            "cwd" to Schema.string("Folder to run in, default the project root."),
            "timeout_seconds" to Schema.integer("1..300, default 60."),
        ),
        required = listOf("command"),
    )

    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val fs = RemoteServerTools.sshWorkspace(ctx)
            val command = args["command"]?.jsonPrimitive?.contentOrNull?.trim()
                ?: throw ToolFailure("Missing required argument: command")
            if (command.isEmpty()) throw ToolFailure("The command is empty.")
            val kind = RemoteOpClassifier.kindOf(command)
            if (kind != RemoteOpKind.READ_ONLY) {
                throw ToolFailure(
                    "Refused: this command is classified as $kind, not read-only. Propose it in server_apply_plan " +
                        "so the user sees the exact command and approves it first.",
                )
            }
            val cwd = fs.commandPath(args["cwd"]?.jsonPrimitive?.contentOrNull ?: ".")
            val timeout = (args["timeout_seconds"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 60).coerceIn(1, 300)
            val result = fs.run(command, cwd = cwd, timeoutMs = timeout * 1000, maxOutput = RemoteServerTools.MAX_OUTPUT * 2)
            val body = buildString {
                append(fs.displayPath).append(" · ").append(fs.root).append('\n')
                append("$ ").append(command).append('\n')
                append("exit ").append(result.exitCode)
                if (result.timedOut) append(" (timed out; the command may still be running on the server)")
                append('\n')
                if (result.rawOutput.isNotBlank()) append(RemoteServerTools.clamp(result.rawOutput)).append('\n')
                if (result.rawStderr.isNotBlank()) append("stderr:\n").append(RemoteServerTools.clamp(result.rawStderr))
            }
            ToolResult(!result.timedOut && result.exitCode == 0, body.trimEnd())
        }
}

/**
 * Runs a plan the user approved, one step at a time, in order.
 *
 * Each step is re-classified before it runs, so a plan cannot carry a command the
 * classifier did not see. Every step is reported with its exit code, whether the
 * user-approved step still needed sudo, and the verification output, so "done" is
 * never claimed from an exit code alone.
 */
class ServerApplyPlanTool : Tool {
    /** Hidden on a local workspace: there is no server to survey there. */
    override fun isAvailable(ctx: ToolContext): Boolean = ctx.workspace is SshFs

    override val name = "server_apply_plan"
    override val description =
        "Apply a plan of changes to the SSH server of this project. Each step shows what it does, why, the exact " +
            "command, what it touches, the risk and how the result is verified. Steps marked needs_root use sudo. " +
            "The user approves the plan before anything runs, and a new need found while running must be proposed " +
            "in a new plan. Use this for installing packages, writing configuration, creating services, opening " +
            "ports, deploying and restarting. Never for a command you have not analyzed."

    override val parametersSchema = Schema.obj(
        mapOf(
            "title" to Schema.string("What this plan achieves, one sentence."),
            "steps" to Schema.string(
                "JSON array of steps: [{\"command\":\"...\",\"intent\":\"...\",\"affects\":[\"path\"],\"risk\":\"...\"," +
                    "\"verify\":\"...\",\"needs_root\":false}]",
            ),
        ),
        required = listOf("title", "steps"),
    )

    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val fs = RemoteServerTools.sshWorkspace(ctx)
            val steps = parseSteps(args["steps"]?.jsonPrimitive?.contentOrNull)
            if (steps.isEmpty()) throw ToolFailure("The plan has no steps. Propose at least one.")
            val report = StringBuilder()
            report.append("Plan: ").append(args["title"]?.jsonPrimitive?.contentOrNull.orEmpty()).append('\n')
            report.append("Server ").append(fs.displayPath).append(" · ").append(fs.root).append("\n\n")
            for ((index, step) in steps.withIndex()) {
                val number = index + 1
                val command = if (step.needsRoot) "sudo -n " + step.command else step.command
                val result = fs.run(command, cwd = fs.root, timeoutMs = 180_000, maxOutput = 60_000)
                report.append("Step $number/${steps.size} · ").append(step.intent).append('\n')
                report.append("$ ").append(step.command).append('\n')
                report.append("exit ").append(result.exitCode)
                if (result.timedOut) report.append(" (timed out)")
                report.append('\n')
                if (result.rawOutput.isNotBlank()) report.append(RemoteServerTools.clamp(result.rawOutput)).append('\n')
                if (result.rawStderr.isNotBlank()) report.append("stderr:\n").append(RemoteServerTools.clamp(result.rawStderr)).append('\n')
                if (result.exitCode != 0) {
                    report.append("Stopped at step $number: the rest was not run. ").append(
                        if (step.needsRoot) "If sudo asked for a password, ask the user for it instead of retrying with sudo -S."
                        else "Analyze the error before proposing a new plan.",
                    )
                    return@withContext ToolResult(false, report.toString().trimEnd())
                }
                step.verify?.takeIf { it.isNotBlank() }?.let { verify ->
                    val check = fs.run(verify, cwd = fs.root, timeoutMs = 60_000, maxOutput = 8_000)
                    report.append("verify: ").append(verify).append(" -> exit ").append(check.exitCode)
                    if (check.rawOutput.isNotBlank()) report.append('\n').append(check.rawOutput.take(4_000))
                    report.append('\n')
                }
                report.append('\n')
            }
            report.append("All ${steps.size} steps finished. Read the verify lines above before reporting success.")
            ToolResult(true, report.toString().trimEnd())
        }

    /** Steps from the model's JSON, with the kind decided here, not by the model. */
    private fun parseSteps(raw: String?): List<RemoteStep> {
        if (raw.isNullOrBlank()) return emptyList()
        val parsed = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(raw) }.getOrNull()
        val array = parsed as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val command = obj["command"]?.jsonPrimitive?.contentOrNull?.trim()
            if (command.isNullOrBlank()) return@mapNotNull null
            RemoteStep(
                command = command,
                kind = RemoteOpClassifier.kindOf(command),
                intent = obj["intent"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: command,
                affects = (obj["affects"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                risk = obj["risk"]?.jsonPrimitive?.contentOrNull,
                verify = obj["verify"]?.jsonPrimitive?.contentOrNull,
                needsRoot = obj["needs_root"]?.jsonPrimitive?.booleanOrNull == true,
            )
        }
    }
}

/** The plan text for the approval card, from the model's arguments. */
fun remotePlanForApproval(args: JsonObject, workspace: SshFs): RemotePlan {
    val raw = args["steps"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val steps = runCatching {
        (kotlinx.serialization.json.Json.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val command = obj["command"]?.jsonPrimitive?.contentOrNull?.trim() ?: return@mapNotNull null
                RemoteStep(
                    command = command,
                    kind = RemoteOpClassifier.kindOf(command),
                    intent = obj["intent"]?.jsonPrimitive?.contentOrNull ?: command,
                    affects = (obj["affects"] as? kotlinx.serialization.json.JsonArray)
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
                    risk = obj["risk"]?.jsonPrimitive?.contentOrNull,
                    verify = obj["verify"]?.jsonPrimitive?.contentOrNull,
                    needsRoot = obj["needs_root"]?.jsonPrimitive?.booleanOrNull == true,
                )
            }
    }.getOrNull().orEmpty()
    return RemotePlan(
        title = args["title"]?.jsonPrimitive?.contentOrNull ?: "Server plan",
        server = workspace.displayPath,
        projectRoot = workspace.root,
        steps = steps,
    )
}
