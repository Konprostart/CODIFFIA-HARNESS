package com.androidharness.app.tools

import okhttp3.OkHttpClient

import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

data class ToolContext(
    val workspace: WorkspaceFs,
    /**
     * Full access mode: tool-internal sandbox layers (shell denylist re-check,
     * cwd containment) are off. The engine has already gated this; tools only
     * honor it, they never enable it themselves.
     */
    val sandboxOff: Boolean = false,
    val sessionId: String? = null,
    /** Scoped to this call by the engine; never shared across chats or concurrent installs. */
    val onPackageProgress: suspend (com.androidharness.app.data.env.PackageInstallStatus) -> Unit = {},
    val imageInputAllowed: Boolean = true,
    val configuration: com.androidharness.app.config.HarnessConfig? = null,
    val skills: com.androidharness.app.skills.SkillStore? = null,
    /**
     * Every registered project (label plus its folders), read at call time. Used to
     * keep one project out of another during a walk, a shell command or a backup,
     * and to keep those apart from this app's own private state.
     */
    val projects: () -> List<ProjectRoots> = { emptyList() },
    /**
     * What may leave the device through scp, sftp, ftp, curl or wget for this
     * command: null when nothing protected is involved, a decision otherwise.
     * Routes and tests may replace it; the default is the real screen.
     */
    val secretDecisions: (String) -> TransferGuard.Decision? = { TransferGuard.decision(it) },
    /**
     * The app, for the few tools that hand something to the system: `app_test` opens
     * Android's package installer, and nothing else about a call depends on it.
     */
    val appContext: android.content.Context? = null,
)

/** A registered project as the guards need it: what to call it and which folders it owns. */
data class ProjectRoots(val name: String, val roots: List<String>)

data class ToolResult(
    val ok: Boolean,
    val output: String,
    /**
     * Optional image rendered inline in the chat transcript and resolved into
     * [ChatMessage.imageData] for vision-capable models.
     */
    val image: com.androidharness.app.core.ImageRef? = null,
    val artifact: com.androidharness.app.artifacts.ChatArtifact? = null,
    val execution: List<com.androidharness.app.data.env.ExecutionReceipt> = emptyList(),
    val research: com.androidharness.app.core.ResearchReceipt? = null,
    val settings: com.androidharness.app.core.SettingsReceipt? = null,
    val chatHistory: com.androidharness.app.core.ChatHistoryReceipt? = null,
    val storageAccess: com.androidharness.app.core.StorageAccessReceipt? = null,
)

class ToolFailure(message: String) : Exception(message)

interface Tool {
    val name: String
    val description: String
    val parametersSchema: JsonObject
    val isReadOnly: Boolean

    fun isAvailable(ctx: ToolContext): Boolean = true

    suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult
}

class ToolRegistry(private val tools: List<Tool>) {
    private val byName = tools.associateBy { it.name }

    fun get(name: String): Tool? = byName[name]
    fun filter(predicate: (Tool) -> Boolean): ToolRegistry = ToolRegistry(byName.values.filter(predicate))

    fun restrictedTo(names: Set<String>?): ToolRegistry =
        if (names == null) this else ToolRegistry(tools.filter { it.name in names })

    /** Run-scoped extras (MCP tools) merge on top of the static set. */
    fun withExtra(extra: List<Tool>): ToolRegistry =
        if (extra.isEmpty()) this else ToolRegistry(tools + extra)

    fun without(names: Set<String>): ToolRegistry =
        if (names.isEmpty()) this else ToolRegistry(tools.filterNot { it.name in names })

    fun schemas(readOnlyOnly: Boolean = false, context: ToolContext? = null) = byName.values
        .filter { (!readOnlyOnly || it.isReadOnly) && (context == null || WorkspaceToolRouting.available(it, context)) }
        .sortedBy { it.name }
        .map {
            com.androidharness.app.llm.ToolSchema(it.name, it.description, WorkspaceToolRouting.schema(it, context?.workspace))
        }

    companion object {
        fun default(
            httpClient: okhttp3.OkHttpClient,
            todoStore: com.androidharness.app.agent.TodoStore,
            bgStore: com.androidharness.app.data.BgProcessStore,
            linuxEnv: com.androidharness.app.data.env.LinuxEnvironmentManager,
            shizuku: com.androidharness.app.data.env.ShizukuManager,
            shellRouter: com.androidharness.app.data.env.ShellTierRouter,
            skills: com.androidharness.app.skills.SkillStore,
            codeGraph: com.androidharness.app.data.env.CodeGraphManager,
            imageStore: com.androidharness.app.data.ImageStore? = null,
            browserController: com.androidharness.app.browser.BrowserController? = null,
            searchApi: () -> com.androidharness.app.tools.SearchApiConfig? = { null },
            artifactLoader: ArtifactLoader? = null,
            toolOutputLoader: ToolOutputLoader? = null,
            fileHistory: com.androidharness.app.data.WorkspaceFileHistory? = null,
            memory: com.androidharness.app.data.MemoryRepository? = null,
            searchApiRefresh: suspend () -> SearchApiConfig? = { searchApi() },
            searchSetup: () -> SearchSetup = { SearchSetup.single(searchApi()) },
            searchSetupRefresh: suspend () -> SearchSetup = { SearchSetup.single(searchApiRefresh()) },
            dhizuku: com.androidharness.app.data.env.DhizukuManager? = null,
            deviceAccess: com.androidharness.app.data.env.DeviceAccessManager? = null,
            pullRequests: (() -> com.androidharness.app.github.PullRequestPublisher?)? = null,
            githubReleases: (() -> com.androidharness.app.github.GitHubReleases?)? = null,
            githubRepository: (suspend (com.androidharness.app.workspace.WorkspaceFs) -> String?)? = null,
            githubToken: (suspend () -> String?)? = null,
            /** Registered Git servers (Settings → Git servers) for the provider API tools. */
            gitProviders: GitProviderHost? = null,
            apkVersion: (suspend (java.io.File) -> Pair<String, Long>?)? = null,
            projectBackup: com.androidharness.app.data.backup.ProjectBackupManager? = null,
            projects: (suspend () -> List<com.androidharness.app.data.db.ProjectEntity>)? = null,
            projectFs: ((com.androidharness.app.data.db.ProjectEntity) -> com.androidharness.app.workspace.WorkspaceFs)? = null,
            sessionMessages: suspend (String) -> List<com.androidharness.app.core.ChatMessage> = { emptyList() },
            appSettings: com.androidharness.app.data.SettingsRepository? = null,
            automations: AutomationToolHost? = null,
            plugins: com.androidharness.app.plugins.PluginManager? = null,
        ): ToolRegistry {
            val baseTools = mutableListOf<Tool>(
                ListDirTool(),
                ReadFileTool(),
                DesignAuditTool(),
                FileInfoTool(),
                WriteFileTool(),
                EditFileTool(),
                MultiEditTool(),
                ApplyPatchTool(),
                SearchFilesTool(),
                GrepTool(),
                ShellTool(linuxEnv, shellRouter),
                // The SSH server of the active project: probe, read-only run, approved plan.
                ServerProbeTool(),
                ServerRunReadOnlyTool(),
                ServerApplyPlanTool(),
                ShellBackgroundTool(bgStore, linuxEnv, shellRouter),
                EnvStatusTool(shizuku, linuxEnv, shellRouter),
                DoctorTool(linuxEnv, shizuku, shellRouter, httpClient),
                ReadLogcatTool(shizuku, router = shellRouter),
                PkgInstallTool(linuxEnv),
                AndroidSdkInstallTool(linuxEnv),
                PkgSearchTool(linuxEnv),
                PkgListTool(linuxEnv),
                BgListTool(bgStore),
                BgKillTool(bgStore),
                GitStatusTool(shellRouter, linuxEnv),
                GitDiffTool(shellRouter, linuxEnv),
                GitLogTool(shellRouter, linuxEnv),
                GitShowTool(shellRouter, linuxEnv),
                GitCommitTool(shellRouter, linuxEnv),
                GitBranchTool(shellRouter, linuxEnv),
                GitBranchManageTool(shellRouter, linuxEnv),
                GitTagTool(shellRouter, linuxEnv),
                GitCheckoutTool(shellRouter, linuxEnv),
                GitPushTool(shellRouter, linuxEnv),
                GitPullTool(shellRouter, linuxEnv),
                CreateDirTool(),
                DeleteFileTool(),
                MoveFileTool(),
                WebFetchTool(httpClient, searchApi = searchApi, refreshApi = searchApiRefresh,
                    renderedReader = browserController?.let { browser -> { budget -> BrowserReadTool(browser, budget) } }),
                WebFetchTool(httpClient, searchApi = searchApi, refreshApi = searchApiRefresh).let { pages ->
                    WebSearchTool(httpClient, searchApi, refreshApi = searchApiRefresh,
                        pageReader = SearchPageReader(pages::readText), setup = searchSetup, refreshSetup = searchSetupRefresh)
                },
                HttpRequestTool(httpClient) { linuxEnv.githubToken() },
                AskUserTool(),
                StorageAccessTool { shellRouter.isAllFilesAccess() },
                VisualGuideTool(),
                TaskTool(),
                MemoryWriteTool(),
                MemoryReadTool(),
                MemorySearchTool(),
                TodoWriteTool(todoStore),
                SkillViewTool(skills),
                SkillsListTool(skills),
                SkillManageTool(skills),
                CodeGraphExploreTool(codeGraph),
                CodeGraphNodeTool(codeGraph),
                CodeGraphImpactTool(codeGraph),
                CodeGraphAffectedTool(codeGraph),
                CodeGraphSyncTool(codeGraph),
            )
            if (appSettings != null) {
                val read: suspend () -> com.androidharness.app.data.AppSettings = { appSettings.settings.first() }
                val skillNames: suspend () -> List<String> = { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { skills.list().map { it.name } } }
                baseTools += AppSettingsFindTool(skillNames, read)
                baseTools += AppSettingsChangeTool(appSettings, skillNames, read)
                if (plugins != null) baseTools += AppPluginsTool(plugins, read)
            }
            if (automations != null) {
                baseTools += AutomationCreateTool(automations)
                baseTools += AutomationListTool(automations)
                baseTools += AutomationManageTool(automations)
            }
            if (dhizuku != null && deviceAccess != null) baseTools += DeviceOwnerShellTool(dhizuku, deviceAccess)
            // Driving the phone needs the device access route; without it the tool stays hidden.
            if (deviceAccess != null) baseTools += AppTestRunnerTool(shellRouter, deviceAccess)
            if (projectBackup != null && projects != null && projectFs != null) {
                baseTools += ProjectBackupTool({ projectBackup }, projects, projectFs)
            }
            if (pullRequests != null) baseTools += GitHubCreatePullRequestTool(pullRequests, sessionMessages)
            // Provider tools for the servers registered in Settings: GitHub, Gitea, GitLab.
            // Custom servers have no API, so these refuse them and git tools do the work.
            if (gitProviders != null) {
                val api = com.androidharness.app.git.GitProviderApi(httpClient)
                baseTools += GitListRepositoriesTool(gitProviders, api)
                baseTools += GitCreatePullRequestTool(gitProviders, api)
            }
            if (githubReleases != null && githubRepository != null && githubToken != null) {
                baseTools += GitHubReleaseTool(githubReleases, githubRepository, githubToken, apkVersion ?: { null })
            }
            if (artifactLoader != null) {
                baseTools.add(CreateArtifactTool(artifactLoader))
                baseTools.add(ReadArtifactTool(artifactLoader))
            }
            if (toolOutputLoader != null) baseTools.add(ReadToolOutputTool(toolOutputLoader))
            if (fileHistory != null) {
                baseTools.add(FileHistoryTool(fileHistory))
                baseTools.add(FileRestoreTool(fileHistory))
            }
            if (memory != null) {
                baseTools.add(RememberTool(memory))
                baseTools.add(RecallTool(memory))
            }
            if (imageStore != null) {
                baseTools.add(ReadImageTool(imageStore))
            }
            if (browserController != null) {
                baseTools.addAll(
                    listOf(
                        BrowserNavigateTool(browserController),
                        BrowserClickTool(browserController),
                        BrowserTypeTool(browserController),
                        BrowserScrollTool(browserController),
                        BrowserEvalTool(browserController),
                        BrowserGetDomTool(browserController),
                        BrowserGetLogsTool(browserController),
                        BrowserScreenshotTool(browserController),
                        BrowserWaitForTool(browserController),
                        BrowserBackTool(browserController),
                        BrowserForwardTool(browserController),
                        BrowserRefreshTool(browserController),
                        BrowserGetUrlTool(browserController),
                        BrowserOpenExternalTool(browserController),
                    )
                )
            }
            return ToolRegistry(baseTools)
        }
    }
}

object Schema {
    fun string(description: String): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    fun integer(description: String): JsonObject = buildJsonObject {
        put("type", "integer")
        put("description", description)
    }

    fun boolean(description: String): JsonObject = buildJsonObject {
        put("type", "boolean")
        put("description", description)
    }

    fun array(items: JsonObject, description: String): JsonObject = buildJsonObject {
        put("type", "array")
        put("description", description)
        put("items", items)
    }

    fun obj(
        properties: Map<String, JsonObject>,
        required: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            properties.forEach { (k, v) -> put(k, v) }
        }
        if (required.isNotEmpty()) {
            putJsonArray("required") { required.forEach { add(it) } }
        }
    }
}
