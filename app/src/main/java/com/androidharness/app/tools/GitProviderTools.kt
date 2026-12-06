package com.androidharness.app.tools

import com.androidharness.app.data.env.GitRemoteProfile
import com.androidharness.app.git.GitProviderApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The owner of the registered Git servers, as the two provider tools need it.
 *
 * [servers] returns the saved profiles, [token] the credential for one of them, and
 * [resolve] finds the profile named by a tool argument. They stay in one small
 * interface so the tools can be tested without the encrypted store.
 */
interface GitProviderHost {
    fun servers(): List<GitRemoteProfile>
    fun token(id: String): String?
    suspend fun resolve(server: String): GitRemoteProfile?
}

/**
 * Lists the repositories an account can reach on one registered Git server.
 *
 * This is the provider-only half of git: GitHub, Gitea and GitLab expose a list
 * through their API, and no `git` command can produce it. Cloning, pulling and
 * pushing stay on the existing git tools, which is why this tool never runs git.
 */
class GitListRepositoriesTool(
    private val host: GitProviderHost,
    private val api: GitProviderApi,
) : Tool {
    override val name = "git_list_repositories"

    override val description =
        "List the repositories an account can reach on one registered Git server (GitHub, Gitea or GitLab). " +
            "Read-only. Returns each repository's owner/name, clone URL, default branch and whether it is private. " +
            "Cloning, pulling and pushing are the ordinary git tools; this only reads the account's list. " +
            "A custom server without an API is refused with that reason instead of failing quietly."

    override val parametersSchema = Schema.obj(
        mapOf(
            "server" to Schema.string("Saved Git server name (or its id) from Settings → Git servers."),
            "limit" to Schema.integer("Repositories to show, 1..50, default 20."),
        ),
        required = listOf("server"),
    )

    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val wanted = args["server"]?.jsonPrimitive?.contentOrNull
                ?: throw ToolFailure("Missing required argument: server")
            val limit = (args["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 20).coerceIn(1, 50)
            val profile = host.resolve(wanted)
                ?: throw ToolFailure("No saved Git server matches \"$wanted\". Add it in Settings → Git servers.")
            if (!api.supports(profile)) {
                throw ToolFailure(
                    "The server \"${profile.label}\" has no API to list repositories from. Standard git " +
                        "operations (clone, pull, push, commit, branch) still work against it.",
                )
            }
            val token = host.token(profile.id) ?: throw ToolFailure("Add a token for \"${profile.label}\" in Settings → Git servers.")
            val repos = api.listRepositories(profile, token).take(limit)
            if (repos.isEmpty()) return@withContext ToolResult(true, "No repositories visible to this token on ${profile.label}.")
            ToolResult(
                true,
                buildString {
                    append("${repos.size} repositories on ${profile.label}:\n")
                    for (repo in repos) {
                        append("- ").append(repo.fullName)
                        repo.defaultBranch?.let { append(" (default ").append(it).append(")") }
                        if (repo.private) append(" [private]")
                        repo.cloneUrl?.let { append("\n  clone: ").append(it) }
                        append('\n')
                    }
                }.trimEnd(),
            )
        }
}

/**
 * Opens a pull request (GitHub, Gitea) or a merge request (GitLab).
 *
 * The branch must already be pushed: this only opens the request, exactly like the
 * existing GitHub tool, and never merges, so the same review step applies to every
 * provider. It is a modifying call, so the user approves it first.
 */
class GitCreatePullRequestTool(
    private val host: GitProviderHost,
    private val api: GitProviderApi,
) : Tool {
    override val name = "git_create_pull_request"

    override val description =
        "Open a pull request (GitHub, Gitea) or merge request (GitLab) on a registered Git server. " +
            "Push the branch with git_push first: this only opens the request and never merges. " +
            "The repository is given as owner/name. A custom server without an API is refused with that reason. " +
            "Runs as a modifying operation, so the user approves it first."

    override val parametersSchema = Schema.obj(
        mapOf(
            "server" to Schema.string("Saved Git server name (or its id) from Settings → Git servers."),
            "repository" to Schema.string("Repository as owner/name (GitLab: group/project)."),
            "head" to Schema.string("The branch with your changes, already pushed."),
            "base" to Schema.string("The branch to merge into, for example main."),
            "title" to Schema.string("Pull request title: a short imperative sentence."),
            "body" to Schema.string("Optional description."),
        ),
        required = listOf("server", "repository", "head", "base", "title"),
    )

    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            fun arg(name: String): String =
                args[name]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: throw ToolFailure("Missing required argument: $name")

            val wanted = arg("server")
            val profile = host.resolve(wanted)
                ?: throw ToolFailure("No saved Git server matches \"$wanted\". Add it in Settings → Git servers.")
            if (!api.supports(profile)) {
                throw ToolFailure(
                    "The server \"${profile.label}\" has no API to open a request on. Standard git " +
                        "operations (clone, pull, push, commit, branch) still work against it.",
                )
            }
            val token = host.token(profile.id) ?: throw ToolFailure("Add a token for \"${profile.label}\" in Settings → Git servers.")
            val repository = arg("repository")
            // Same rule the dialog applies, so the agent cannot send a path the API would misread.
            if (!repository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) {
                throw ToolFailure("Give the repository as owner/name.")
            }
            val request = api.createPullRequest(
                profile = profile,
                token = token,
                repository = repository,
                head = arg("head"),
                base = arg("base"),
                title = arg("title"),
                body = args["body"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            )
            val noun = if (profile.kind == com.androidharness.app.data.env.GitHostKind.GITLAB) "merge request" else "pull request"
            ToolResult(
                true,
                buildString {
                    append("Opened $noun")
                    request.number?.let { append(" #").append(it) }
                    request.title?.let { append(": ").append(it) }
                    request.url?.let { append("\n").append(it) }
                },
            )
        }
}

/**
 * Finds the saved server a tool argument names: exact id, then exact label
 * (case-insensitive), then a single server whose label contains the words.
 *
 * Ambiguity is answered with nothing rather than a guess, so "work" can never
 * silently pick between two servers the user means differently.
 */
fun resolveGitServer(servers: List<GitRemoteProfile>, wanted: String): GitRemoteProfile? {
    val needle = wanted.trim()
    if (needle.isEmpty()) return null
    servers.firstOrNull { it.id == needle }?.let { return it }
    servers.firstOrNull { it.label.equals(needle, ignoreCase = true) }?.let { return it }
    val partial = servers.filter { it.label.contains(needle, ignoreCase = true) }
    return partial.singleOrNull()
}
