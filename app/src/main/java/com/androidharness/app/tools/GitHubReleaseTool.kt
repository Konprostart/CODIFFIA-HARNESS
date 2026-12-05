package com.androidharness.app.tools

import com.androidharness.app.github.GitHubOperationFailure
import com.androidharness.app.github.GitHubReleases
import com.androidharness.app.github.redactGitHubSecrets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest

/**
 * Publishes an already-built APK to a GitHub release of the workspace repository.
 *
 * It never builds, never tags and never overwrites: the caller runs the existing
 * APK workflow, tags with `git_tag`, then asks for publication here. Everything it
 * does is a modifying action, so the engine's approval card runs first.
 */
class GitHubReleaseTool(
    private val service: () -> GitHubReleases?,
    private val repository: suspend (com.androidharness.app.workspace.WorkspaceFs) -> String?,
    private val token: suspend () -> String?,
    /** Reads (versionName, versionCode) from the APK's manifest, or null when unreadable. */
    private val apkVersion: suspend (File) -> Pair<String, Long>? = { null },
) : Tool {
    override val name = "github_release"
    override val description =
        "Publish a built APK to a GitHub release of the workspace repository, or list existing " +
            "releases. action='list' shows recent releases with their assets; action='publish' " +
            "creates a release for an ALREADY EXISTING tag (this never creates or moves a tag), " +
            "uploads the APK, and writes a matching .sha256 file next to it. A tag that already " +
            "has a release is refused rather than overwritten, so publishing twice cannot " +
            "rewrite a published release. The tag must name the APK's own version: a tag such as " +
            "v1.0 is accepted for an APK whose versionName is 1.0, and a mismatch is refused " +
            "before anything is uploaded. Build and tag first: run the APK workflow, then " +
            "git_tag, then this. Runs as a modifying operation, so the user approves it first."
    override val parametersSchema = Schema.obj(
        mapOf(
            "action" to Schema.string("list | publish (required)."),
            "tag" to Schema.string("publish: the existing git tag this release belongs to (required)."),
            "apk" to Schema.string("publish: workspace path of the built APK to upload (required)."),
            "name" to Schema.string("publish: release title (default: the tag)."),
            "body" to Schema.string("publish: release notes in Markdown."),
            "draft" to Schema.string("publish: pass \"true\" to create the release as a draft."),
            "prerelease" to Schema.string("publish: pass \"true\" to mark it a prerelease."),
        ),
        required = listOf("action"),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: throw ToolFailure("Missing required argument: action")
        val releases = service() ?: throw ToolFailure("GitHub releases are unavailable right now.")
        val repo = repository(ctx.workspace)?.takeIf { it.contains('/') }
            ?: throw ToolFailure("The workspace repository is not connected to GitHub. Connect a repository first.")
        val credential = token()?.takeIf { it.isNotBlank() }
            ?: throw ToolFailure("Connect a GitHub account or add a personal access token to publish a release.")

        try {
            when (action) {
                "list" -> {
                    val found = releases.list(repo, credential)
                    if (found.isEmpty()) ToolResult(true, "No releases in $repo yet.")
                    else ToolResult(true, "Releases in $repo:\n" + found.joinToString("\n") { "• " + it.line() })
                }
                "publish" -> publish(releases, repo, credential, args, ctx)
                else -> throw ToolFailure("Unknown action '$action' (use list or publish)")
            }
        } catch (e: ToolFailure) {
            throw e
        } catch (e: GitHubOperationFailure) {
            throw ToolFailure(redactGitHubSecrets(e.message.orEmpty()))
        } catch (e: Exception) {
            throw ToolFailure(redactGitHubSecrets(e.message ?: "Could not reach GitHub."))
        }
    }

    /**
     * True when [tag] names [versionName]. Accepts a leading v, matching what `git_tag` and
     * the release notes already use, and compares the numeric core so v1.0 == 1.0.
     */
    internal fun tagMatchesVersion(tag: String, versionName: String): Boolean {
        // Compare the numeric core part by part so 1.0 and 1.0.0 agree, which a plain
        // string comparison would wrongly reject.
        val wanted = versionParts(versionName) ?: return true
        val claimed = versionParts(tag) ?: return true
        val size = maxOf(wanted.size, claimed.size)
        for (index in 0 until size) {
            val a = claimed.getOrElse(index) { 0 }
            val b = wanted.getOrElse(index) { 0 }
            if (a != b) return false
        }
        return true
    }

    /** The dotted numeric core of a version, ignoring a leading v and any -/+ suffix. */
    internal fun versionParts(value: String): List<Int>? {
        val core = value.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').substringBefore('+').trim()
        if (core.isEmpty()) return null
        val parts = core.split('.').map { it.toIntOrNull() ?: return null }
        return parts
    }

    private suspend fun publish(
        releases: GitHubReleases,
        repo: String,
        credential: String,
        args: JsonObject,
        ctx: ToolContext,
    ): ToolResult {
        val tag = args["tag"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: throw ToolFailure("Missing required argument: tag")
        if (tag.isEmpty()) throw ToolFailure("Tag must not be empty.")
        val apkPath = args["apk"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: throw ToolFailure("Missing required argument: apk")
        val root = ctx.workspace.shellRoot
            ?: throw ToolFailure("This workspace has no filesystem path to read the APK from.")
        val apk = File(apkPath).let { if (it.isAbsolute) it else File(root, apkPath) }
        if (!apk.isFile) throw ToolFailure("APK not found: $apkPath")

        // The tag must name the version inside the APK, so a stale or wrong build cannot be
        // published under a version it does not carry. Unreadable versions stay allowed: a
        // plain APK path outside this app still has to work.
        apkVersion(apk)?.let { (versionName, versionCode) ->
            if (!tagMatchesVersion(tag, versionName)) {
                throw ToolFailure(
                    "Tag '$tag' does not match this APK's version $versionName (versionCode $versionCode). " +
                        "Tag the build you are publishing, for example v$versionName.",
                )
            }
        }

        // A release for this tag is an existing publication; refuse rather than edit it.
        releases.findByTag(repo, tag, credential)?.let {
            throw ToolFailure(
                "Tag '$tag' already has a release in $repo. This tool does not overwrite releases; " +
                    "use a new tag for a new version.",
            )
        }

        val name = args["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: tag
        val body = args["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val draft = args["draft"]?.jsonPrimitive?.contentOrNull == "true"
        val prerelease = args["prerelease"]?.jsonPrimitive?.contentOrNull == "true"

        val created = releases.create(repo, credential, tag, name, body, draft, prerelease)
        val uploadUrl = releases.uploadUrl(repo, credential, tag)
            ?: throw ToolFailure("GitHub did not return an upload URL for the new release.")

        val apkName = apk.name
        releases.uploadAsset(repo, credential, created, apk, apkName, "application/vnd.android.package-archive", uploadUrl)

        // The checksum file is written from the same bytes that were just uploaded.
        val digest = MessageDigest.getInstance("SHA-256").digest(apk.readBytes()).joinToString("") { "%02x".format(it) }
        val checksumName = "$apkName.sha256"
        val checksum = File(apk.parentFile, checksumName).apply { writeText("$digest  $apkName\n") }
        releases.uploadAsset(repo, credential, created, checksum, checksumName, "text/plain", uploadUrl)

        return ToolResult(
            true,
            buildString {
                append("Published $tag in $repo")
                if (draft) append(" (draft)")
                if (prerelease) append(" (prerelease)")
                append(".\nAsset: $apkName\nSHA-256: ").append(digest)
                append("\nChecksum asset: ").append(checksumName)
            },
        )
    }
}
