package com.androidharness.app

import com.androidharness.app.data.toBackup

import android.app.Application
import android.content.Context
import android.webkit.WebView
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.room.Room
import com.androidharness.app.agent.AgentEngine
import com.androidharness.app.agent.TodoStore
import com.androidharness.app.data.ChatBackupManager
import com.androidharness.app.data.CheckpointStore
import com.androidharness.app.data.ImageStore
import com.androidharness.app.data.KeyStoreManager
import com.androidharness.app.data.ProviderRepository
import com.androidharness.app.data.SessionRepository
import com.androidharness.app.data.SettingsRepository
import com.androidharness.app.data.db.AppDatabase
import com.androidharness.app.data.db.ToolTimingRetention
import com.androidharness.app.llm.ProviderFactory
import com.androidharness.app.llm.effectiveApiKey
import com.androidharness.app.tools.ToolRegistry
import com.androidharness.app.workspace.WorkspaceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class HarnessApp : Application() {
    private val memoryScope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        com.androidharness.app.local.GpuDeliveryFactory.attach(this)
        // Before anything can throw: a crash in startup is exactly the one worth keeping.
        com.androidharness.app.diagnostics.DiagnosticsCrashReporter.install(base)
    }
    lateinit var container: AppContainer
        private set

    @OptIn(ExperimentalFoundationApi::class)
    override fun onCreate() {
        super.onCreate()
        // Paused LazyColumn prefetch crashes in LayoutNode.onChildRemoved when chat items change.
        ComposeFoundationFlags.isPausableCompositionInPrefetchEnabled = false
        WebView.enableSlowWholeDocumentDraw()
        // Before any workspace is resolved, so no tool ever sees a filtered shared-storage tree.
        com.androidharness.app.data.env.StorageGate.install(packageName,
            granted = { com.androidharness.app.data.env.StorageAccess.isGranted(this) })
        container = AppContainer(this)
        com.androidharness.app.data.env.StorageGate.installPrivilegedRoute { cwd ->
            container.deviceAccess.liveTier(cwd).let {
                it == com.androidharness.app.data.env.ExecutionTier.ROOT || it == com.androidharness.app.data.env.ExecutionTier.PRIVILEGED
            }
        }
        memoryScope.launch { container.settings.ensureRumbleCombo() }
        // A force stop clears every alarm without telling the app, so set them again on each start.
        memoryScope.launch { runCatching { container.reminders.rescheduleAll() } }
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::container.isInitialized && level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            memoryScope.launch { container.localModels.releaseCachedModel() }
        }
    }
    override fun onLowMemory() {
        super.onLowMemory()
        if (::container.isInitialized) memoryScope.launch { container.localModels.releaseCachedModel() }
    }
}

class AppContainer(val appContext: Context) {
    /** Deep-link channel: run-result notifications deliver a session id here. */
    val pendingSessionId = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)
    val pendingSubagentChat = kotlinx.coroutines.flow.MutableStateFlow<Pair<String, String>?>(null)
    /** Successful repository imports open their own files, independent of the old chat's workspace. */
    val pendingImportedWorkspace = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** Share-target channel: content awaiting a regular Chat destination and draft import. */
    val pendingShare = kotlinx.coroutines.flow.MutableStateFlow<com.androidharness.app.data.PendingShare?>(null)

    /** Selected-code prompt waiting for its specific chat composer. */
    val pendingCodeDraft = kotlinx.coroutines.flow.MutableStateFlow<com.androidharness.app.ui.files.CodeChatDraft?>(null)

    /** Build/test failure prompt waiting for a fresh chat to run it. */
    val pendingAgentPrompt = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** In-app nav channel: a screen asking Settings to scroll to a section. */
    val pendingSettingsScroll = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    val keys = KeyStoreManager(appContext)
    init { com.androidharness.app.llm.ProviderNetwork.settings = keys::providerProxy }
    val settings = SettingsRepository(appContext)

    /** Durable request log; opened lazily so a user who never enables it pays nothing. */
    val debugLog: com.androidharness.app.llm.debug.DebugLogRepository by lazy {
        com.androidharness.app.llm.debug.DebugLogRepository(
            com.androidharness.app.llm.debug.DebugLogDatabase.open(appContext).dao(),
        ) { id -> db.dao().session(id)?.title }
    }

    @Volatile private var debugPersist = false

    init {
        // Provider debug console: persisted switches. History lives in its own database,
        // so nothing has to be restored into memory at startup.
        val debugCapture = com.androidharness.app.llm.debug.DebugCapture
        // The file-based archive is gone; drop its leftover so no old log lingers.
        runCatching { java.io.File(appContext.filesDir, "provider-debug-traces.enc").delete() }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
            settings.settings.collect { value ->
                debugCapture.enabled = value.debugConsoleEnabled
                debugCapture.captureBodies = value.debugConsoleBodies
                debugPersist = value.debugConsolePersist && value.debugConsoleEnabled
            }
        }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
            // A live stream republishes every half second; debounce the write so a
            // running answer does not hit SQLite on every event.
            var pending: kotlinx.coroutines.Job? = null
            debugCapture.store.traces.collect { traces ->
                if (!debugPersist) return@collect
                pending?.cancel()
                pending = launch {
                    kotlinx.coroutines.delay(800)
                    debugLog.save(traces)
                    debugLog.prune()
                }
            }
        }
    }
    private val configurationRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val pluginManager = com.androidharness.app.plugins.PluginManager(appContext, configurationRevision,
        com.androidharness.app.plugins.PluginDownloads(githubToken = { github.accessToken() })) { pluginRuntime }
    private val pluginRuntime by lazy {
        object : com.androidharness.app.plugins.PluginRuntime {
            override val ready get() = linuxEnv.isReady
            override suspend fun available(wanted: List<String>): List<String> {
                val index = linuxEnv.getPackageIndex()
                // A fresh environment needs its core shell before any runtime can start.
                val core = if (linuxEnv.bashExecutable() == null) linuxEnv.corePackages else emptyList()
                return (core + wanted).distinct().filter { it in index }
            }
            override suspend fun install(packages: List<String>, requester: String,
                progress: suspend (com.androidharness.app.data.env.PackageInstallStatus) -> Unit) {
                if (packages.isNotEmpty()) linuxEnv.install(packages, requester, progress).getOrThrow()
            }
            override fun process(command: String) = linuxEnv.shellProcessBuilder(command)
        }
    }
    val configuration = com.androidharness.app.config.HarnessConfigRepository(appContext, keys, pluginManager, configurationRevision)
    val pluginHooks = com.androidharness.app.config.PluginHooks(appContext) { linuxEnv.shellProcessBuilder(it) }
    init {
        // Plugins with automatic updates are checked shortly after start, away from the first screen's work.
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            kotlinx.coroutines.delay(30_000)
            runCatching { pluginManager.autoUpdate() }
        }
    }
    internal val runtimePolicy = AppRuntimePolicy(appContext, settings)
    /** Voice providers (speech-to-text and text-to-speech) with per-provider keys. */
    val voiceProviders = com.androidharness.app.data.audio.VoiceProviderRepository(appContext, keys)
    /** Microsoft Edge voice catalogue, cached on disk for a day. */
    val edgeVoices = com.androidharness.app.data.audio.EdgeVoiceCatalog(appContext)
    /** Keeps the advertised Edge build current so read-aloud is not refused. */
    val edgeVersion = com.androidharness.app.data.audio.EdgeVersionProvider(appContext)
    /** Reads assistant replies with Android TTS or the selected voice provider. */
    val tts = com.androidharness.app.data.audio.TtsController(appContext, settings, keys, voiceProviders, edgeVoices, edgeVersion)
    internal val editorScope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val editorDrafts = com.androidharness.app.ui.files.EditorDraftStore(
        java.io.File(appContext.noBackupFilesDir, "editor-drafts"), editorScope)
    internal val editorTabs = com.androidharness.app.ui.files.EditorTabsStore(
        java.io.File(appContext.noBackupFilesDir, "editor-tabs"), editorScope)
    val localModels = com.androidharness.app.local.LocalModelManager(appContext)
    val chatGpt = com.androidharness.app.chatgpt.ChatGptAccounts(keys::chatGptCredentials, keys::putChatGptCredentials,
        onConnected = { config ->
            settings.setActiveSelection(config.id, config.model)
        }, onDisconnected = { id ->
            runManager.runningSessionIds.value.filter {
                val saved = runManager.controls.flow(it).value
                saved.provider?.id == id || id in saved.usedProviderIds ||
                    runManager.subagents.runs.value.any { run -> run.sessionId == it && run.status.active && run.providerId == id }
            }
                .forEach { runManager.stopAndJoin(it) }
        })
    val providers: ProviderRepository = ProviderRepository(appContext, keys, localModels, chatGpt, settings)

    init {
        com.androidharness.app.llm.RotatingKeyProvider.pools = providers::controls
        ProviderFactory.chatGptProvider = com.androidharness.app.chatgpt.ChatGptProvider(chatGpt::accessToken,
            modelEntry = { id, model -> chatGpt.state.value.accounts.firstOrNull { it.providerId == id }?.models?.firstOrNull { it.id == model } })
        com.androidharness.app.llm.ModelCatalog.chatGptModels = { chatGpt.refreshModels(it) }
        ProviderFactory.localProvider = com.androidharness.app.local.LocalModelProvider(localModels) {
            settings.settings.first().localModelAgentContext
        }
    }
    val screenshotPolicy = com.androidharness.app.data.ScreenshotPolicy()

    /** The database the Diagnostics screen reads its own aggregates from. */
    val db get() = database
    private val database = Room.databaseBuilder(appContext, AppDatabase::class.java, "harness.db")
        .addMigrations(
            AppDatabase.MIGRATION_33_34, AppDatabase.MIGRATION_32_33, AppDatabase.MIGRATION_31_32, AppDatabase.MIGRATION_30_31, AppDatabase.MIGRATION_29_30, AppDatabase.MIGRATION_28_29, AppDatabase.MIGRATION_27_28, AppDatabase.MIGRATION_26_27, AppDatabase.MIGRATION_25_26, AppDatabase.MIGRATION_24_25, AppDatabase.MIGRATION_23_24, AppDatabase.MIGRATION_22_23, AppDatabase.MIGRATION_21_22, AppDatabase.MIGRATION_20_21, AppDatabase.MIGRATION_19_20, AppDatabase.MIGRATION_18_19, AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6,
            AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8,
            AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18,
        )
        .addCallback(AppDatabase.OVERSIZED_ROW_SANITIZER)
        // A database with no migration path fails loudly instead of being wiped: chats,
        // projects and memories are the user's data, and losing them to a missing migration
        // is worse than an error that says which version cannot be reached. The v4 floor
        // below is where the chain starts, so every install from v4 on has a path.
        .fallbackToDestructiveMigrationFrom(false, 1, 2, 3)
        .build()
    val images = ImageStore(appContext)
    /** On-device text reading for models that cannot see images. */
    val imageText = com.androidharness.app.data.ImageText(images)
    val sessions = SessionRepository(db, images)
    val memory = com.androidharness.app.data.MemoryRepository(db, settings)
    val chatModels = com.androidharness.app.data.ChatModelRepository(settings, providers, sessions)
    suspend fun startChatAgent(profile: com.androidharness.app.data.ChatAgentProfile): String {
        profile.validated()
        val id = sessions.createSession(profile.name, workspace.currentProjectOnce().id,
            com.androidharness.app.data.ConversationConfig(kind = com.androidharness.app.data.ConversationKind.CHAT, agent = profile))
        chatModels.initialize(id)
        settings.setLastActiveSessionId(id)
        return id
    }

    private suspend fun canRecallChat(from: String?, target: String): Boolean {
        val source = from?.let { sessions.session(it) } ?: return false
        val destination = sessions.session(target) ?: return false
        val config = com.androidharness.app.data.ConversationConfig.decode(source.conversationJson)
        return com.androidharness.app.data.ChatHistoryPolicy.canRead(config,
            com.androidharness.app.data.ConversationConfig.decode(destination.conversationJson), settings.settings.first())
    }
    val chatBackup by lazy { ChatBackupManager(db, appContext, workspace) }
    val snippets = com.androidharness.app.data.SnippetRepository(db.dao())

    val sshConnections = com.androidharness.app.workspace.SshConnections(keys)
    val workspace = WorkspaceManager(appContext, db.dao(), sshConnections)
    val fileHistory = com.androidharness.app.data.WorkspaceFileHistory(java.io.File(appContext.filesDir, "workspace-file-history"))
    val checkpoints = CheckpointStore(db.dao(), fileHistory)

    val todoStore = TodoStore()
    val repoMap = com.androidharness.app.repomap.RepoMapCache()
    private val fetchClient = OkHttpClient()

    /** The same client the tools use, for settings screens that talk to a provider API. */
    val httpClient: OkHttpClient get() = fetchClient
    val linuxEnv =
        com.androidharness.app.data.env.LinuxEnvironmentManager(
            appContext,
            githubTokenProvider = { keys.githubToken() },
            gitRemotesProvider = { keys.gitRemoteAuth() },
        )
    val wirelessAdb = com.androidharness.app.data.env.adb.WirelessAdbManager(appContext)
    val shizuku = com.androidharness.app.data.env.ShizukuManager(appContext, wireless = wirelessAdb)
    val dhizuku = com.androidharness.app.data.env.DhizukuManager(appContext)
    val deviceAccess = com.androidharness.app.data.env.DeviceAccessManager(appContext, shizuku, linuxEnv,
        projectForSession = { sessions.session(it)?.projectId }, dhizuku = dhizuku)
    val shellRouter = com.androidharness.app.data.env.ShellTierRouter(appContext, shizuku, linuxEnv, deviceAccess)
    val codeGraph = com.androidharness.app.data.env.CodeGraphManager(linuxEnv, shellRouter)
    private val deployScope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // Package-set changes must invalidate the deployed-copy cache, or the
        // privileged tier keeps serving the old toolchain until a restart.
        // The new package set is also re-staged and deployed right away, in the
        // background, so the work overlaps the model's next turn instead of
        // stalling the first privileged shell command after an install.
        linuxEnv.deployStateListener = {
            shizuku.invalidateDeployState()
            if (shizuku.state.value == com.androidharness.app.data.env.ShizukuState.GRANTED &&
                shizuku.serviceState.value.isReady
            ) {
                deployScope.launch {
                    runCatching { linuxEnv.ensureShellDeploy(shizuku) }
                        .onFailure { android.util.Log.e("HarnessApp", "background shell-tier deploy failed", it) }
                }
            }
        }

        // Timing rows are written on every tool call; prune old ones once, off the main
        // thread, and tolerate a failure: a full disk must not stop the app from starting.
        deployScope.launch {
            runCatching {
                val dao = db.dao()
                ToolTimingRetention.run(dao, dao.maintenanceRanAt(ToolTimingRetention.MARKER))
            }.onFailure { android.util.Log.w("HarnessApp", "tool timing retention skipped", it) }
        }
    }

    val updates = com.androidharness.app.data.update.UpdateManager(appContext, deviceAccess)
    internal val sync by lazy { com.androidharness.app.data.transfer.SyncManager(keys, sshConnections) { fs, action ->
        runManager.withIdleWorkspace(fs, "Stop running tasks in this workspace before syncing files.", action)
    } }
    internal val ftpShare by lazy { com.androidharness.app.data.transfer.FtpShareManager(appContext) { fs, action ->
        runManager.withIdleWorkspace(fs, "Stop running tasks in this workspace before changing shared files.", action)
    } }
    val backgroundProcesses = com.androidharness.app.data.BgProcessStore(
        appContext, linuxEnv, shizuku, workspaceRoot = workspace.appPrivateRoot, deviceAccess = deviceAccess,
    )

    init { deviceAccess.stopBackgroundTasks = backgroundProcesses::stopPrivilegedTasks }

    /**
     * Writes one diagnostics report to a file under `filesDir/diagnostics/reports` and returns
     * a sentence describing the outcome.
     *
     * The whole text goes through [com.androidharness.app.tools.SecretRedactor] before it is
     * written, so a stack trace or a log line that carries a token cannot put it on disk.
     * No chat content is read: the report is versions, crash excerpts, timings and states.
     */
    suspend fun exportDiagnostics(): String = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            val snapshot = com.androidharness.app.diagnostics.DiagnosticsCollector.snapshot(
                appContext, database,
                versionName = com.androidharness.app.BuildConfig.VERSION_NAME,
                versionCode = com.androidharness.app.BuildConfig.VERSION_CODE.toLong(),
            )
            val crashes = com.androidharness.app.diagnostics.LocalCrashSender.reports(appContext)
                .take(3)
                .mapNotNull { file -> runCatching { file.readText().take(4_000) }.getOrNull() }
            val processes = runCatching { backgroundProcesses.listForDisplay() }.getOrDefault(emptyList())
                .map { (entry, alive) -> "${entry.command.take(120)} · ${if (alive) "running" else "finished"}" }
            val logs = runCatching {
                debugLog.load(System.currentTimeMillis() - 6 * 60 * 60 * 1000L, null, failedOnly = true, limit = 20)
                    .joinToString("\n") { trace ->
                        // Only what identifies the request: no headers, no bodies.
                        "${trace.startedAt} ${trace.method} ${trace.statusCode ?: "no status"} ${trace.providerName}"
                    }
            }.getOrDefault("")

            val text = com.androidharness.app.diagnostics.DiagnosticsExport.render(
                snapshot = snapshot,
                providerLabel = "stored providers",
                providerState = com.androidharness.app.diagnostics.providerHealth(
                    configured = true, lastOk = null, lastAt = null, error = null,
                ),
                providerDetail = "Request history is not retained by this app.",
                agentLabel = "run manager",
                agentState = com.androidharness.app.diagnostics.agentState(
                    running = runManager.runningSessionIds.value.isNotEmpty(), waiting = false, lastFailed = false,
                ),
                agentDetail = "Active runs: ${runManager.runningSessionIds.value.size}",
                backgroundSummary = processes,
                crashExcerpts = crashes,
                recentLogs = logs,
            )
            val redacted = com.androidharness.app.diagnostics.DiagnosticsExport.redact(text)
            val dir = java.io.File(java.io.File(appContext.filesDir, "diagnostics"), "reports").apply { mkdirs() }
            val file = java.io.File(dir, "diagnostics-${System.currentTimeMillis()}.txt")
            file.writeText(redacted)
            // Old exports are large and one-off; keep the newest handful.
            dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }?.sortedByDescending { it.name }?.drop(5)?.forEach { it.delete() }
            "Saved ${file.name} (${redacted.length / 1024} KB)"
        }.getOrElse { "Export failed: ${it.message}" }
    }

    @Volatile
    private var projectSkillsDir: java.io.File? = null
    private val disabledSkills = AtomicReference<Set<String>>(emptySet())
    private val webSearchProvider = AtomicReference("keyless")
    private val disabledSearchProviders = AtomicReference<Set<String>>(emptySet())
    private val searchKeyMigrated = AtomicBoolean(false)

    /**
     * Every search provider web_search may use, resolved per call so Settings changes
     * apply to the very next search without a restart. Tool descriptions read this
     * without rotating keys so listing the tools does not skip a key's turn.
     */
    val searchSetup: com.androidharness.app.tools.SearchSetup
        get() = buildSearchSetup(disabledSearchProviders.get(), rotate = false)

    /** The provider web_fetch borrows page extraction from: Tavily when it is on, else the first ready one. */
    val searchApiConfig: com.androidharness.app.tools.SearchApiConfig?
        get() = searchSetup.let { it.config("tavily") ?: it.apis.firstOrNull() }

    private fun buildSearchSetup(disabled: Set<String>, rotate: Boolean): com.androidharness.app.tools.SearchSetup {
        val apis = com.androidharness.app.tools.SearchProviders.apis.filter { it.id !in disabled }.mapNotNull { info ->
            searchApiConfigFor(info.id, rotate).takeIf { it.keys.isNotEmpty() || info.sharedKey != null }
        }
        return com.androidharness.app.tools.SearchSetup(apis, keyless = com.androidharness.app.tools.SearchProviders.KEYLESS !in disabled)
    }

    /**
     * Enabled keys in this call's order: rotation moves the start key, the rest are
     * failover. Tool descriptions read it without [rotate] so they do not skip a turn.
     */
    private fun searchApiConfigFor(provider: String, rotate: Boolean = true): com.androidharness.app.tools.SearchApiConfig {
        val pool = runCatching { keys.searchKeyPool(provider) }.getOrNull()
            ?: return com.androidharness.app.tools.SearchApiConfig(provider, keys.searchApiKey(provider).orEmpty())
        val ordered = (if (rotate) com.androidharness.app.llm.RotatingKeyProvider.orderedKeys("search:$provider", pool)
            else pool.keys.filter { it.enabled }).map { it.value }
        return com.androidharness.app.tools.SearchApiConfig(provider, ordered.firstOrNull().orEmpty(), ordered.drop(1))
    }

    private suspend fun resolveSearchSetup(): com.androidharness.app.tools.SearchSetup {
        val current = settings.settings.first()
        keys.migrateLegacySearchKey(current.webSearchProvider)
        webSearchProvider.set(current.webSearchProvider)
        disabledSearchProviders.set(current.disabledSearchProviders)
        return buildSearchSetup(current.disabledSearchProviders, rotate = true)
    }

    private suspend fun resolveSearchApiConfig(): com.androidharness.app.tools.SearchApiConfig? =
        resolveSearchSetup().let { it.config("tavily") ?: it.apis.firstOrNull() }

    private val cavemanSettings = AtomicReference(com.androidharness.app.data.AppSettings())
    val skills = com.androidharness.app.skills.SkillStore(
        bundled = com.androidharness.app.skills.SkillAssets.load(appContext.assets),
        userDir = java.io.File(appContext.filesDir, "skills").apply { mkdirs() },
        projectDir = { projectSkillsDir },
        disabled = { disabledSkills.get() },
        optionalBundled = {
            if (cavemanSettings.get().cavemanInstalled) com.androidharness.app.caveman.CavemanPolicy.skills else emptyMap()
        },
    )
    val browser = com.androidharness.app.browser.BrowserController(appContext, images)
    val registry = ToolRegistry.default(
        fetchClient, todoStore, backgroundProcesses, linuxEnv, shizuku, shellRouter, skills, codeGraph,
        imageStore = images,
        browserController = browser,
        searchApi = { searchApiConfig },
        searchApiRefresh = ::resolveSearchApiConfig,
        searchSetup = { searchSetup },
        searchSetupRefresh = ::resolveSearchSetup,
        artifactLoader = sessions::artifacts,
        toolOutputLoader = sessions::toolOutput,
        fileHistory = fileHistory,
        memory = memory,
        dhizuku = dhizuku,
        deviceAccess = deviceAccess,
        // Declared below; resolved on each call, after construction.
        pullRequests = { githubRepositories },
        githubReleases = { com.androidharness.app.github.GitHubReleases(github.api) },
        githubRepository = { fs ->
            runCatching {
                com.androidharness.app.github.gitHubRepositoryUrl(githubRepositories.inspect(fs).remoteUrl)
            }.getOrNull()
        },
        githubToken = { runCatching { github.accessToken() }.getOrNull() },
        // Read the version from the APK itself, so the tag is checked against the build being
        // published rather than against this app's own Gradle value.
        projectBackup = com.androidharness.app.data.backup.ProjectBackupManager(
            appContext,
            checkpoints = { sessionIds -> fileHistory.snapshot(sessionIds) },
            sessionsForProject = { projectId -> db.dao().workProjectSessions(projectId).map { it.id } },
            importCheckpoints = { snapshots, mapping, workspace -> fileHistory.importFrom(snapshots, mapping, workspace) },
            restoreChats = { sessions -> chatBackup.importSessions(sessions) },
            // Another project's folder is never read, however the two are nested.
            excludedRoots = { exported ->
                workspace.projects.first().mapNotNull { entity ->
                    if (entity.id == exported.id) null
                    else runCatching { workspace.fsFor(entity).shellRoot?.canonicalPath }.getOrNull()
                }
            },
            chatsForProject = { projectId ->
                db.dao().workProjectSessions(projectId).map { session ->
                    // toBackup is the encoder the chat backup already uses.
                    session.toBackup(
                        rows = db.dao().messages(session.id),
                        usage = emptyList(),
                        versions = db.dao().answerVersionsFor(session.id),
                        saved = db.dao().savedAnswersFor(session.id),
                    )
                }
            },
        ),
        projects = { workspace.projects.first() },
        projectFs = { project -> workspace.fsFor(project) },
        apkVersion = version@{ apk ->
            val info = appContext.packageManager.getPackageArchiveInfo(
                apk.absolutePath, android.content.pm.PackageManager.GET_ACTIVITIES,
            ) ?: return@version null
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            info.versionName?.takeIf { it.isNotBlank() }?.let { it to code }
        },
        sessionMessages = { sessions.messages(it) },
        appSettings = settings,
        plugins = pluginManager,
        // Declared below; resolved on each call, after construction.
        automations = com.androidharness.app.tools.AutomationToolHost(
            target = { sid ->
                val session = sessions.session(sid)
                val project = session?.projectId?.let { db.dao().project(it) }
                if (project == null) null else {
                    val provider = runManager.controls.flow(sid).value.provider
                    com.androidharness.app.tools.AutomationTarget(project.id, project.name, provider?.id, provider?.model)
                }
            },
            manager = { automation },
        ),
        // Registered Git servers, read from the encrypted store on every call.
        gitProviders = object : com.androidharness.app.tools.GitProviderHost {
            override fun servers() = keys.gitRemoteProfiles()
            override fun token(id: String) = keys.gitRemoteToken(id)
            override suspend fun resolve(server: String) =
                com.androidharness.app.tools.resolveGitServer(keys.gitRemoteProfiles(), server)
        },
    )
    val mcp = com.androidharness.app.tools.mcp.McpManager(appContext, linuxEnv, keys, codeGraph, configuration)
    val github = com.androidharness.app.github.GitHubAuth(BuildConfig.GITHUB_CLIENT_ID,
        keys::githubCredential, keys::putGitHubCredential, { refreshGitHubAuth() })
    fun routedProvider(): com.androidharness.app.llm.LlmProvider =
        com.androidharness.app.llm.FallbackProvider(
                factory = ProviderFactory::create,
                resolve = { target ->
                    providers.providers.first().firstOrNull { it.id == target.providerId && it.enabled }
                        ?.takeIf { provider -> com.androidharness.app.llm.ProviderModelSearch.models(provider, providers.catalog(target.providerId)).any { it.id == target.model } }
                        ?.copy(model = target.model)
                },
                keyFor = { config ->
                    if (config.id == com.androidharness.app.llm.HarnessProvider.ID) providers.harnessApiKey()
                    else {
                        val live = providers.providers.first().firstOrNull { it.id == config.id }
                        if (live == null || live.baseUrl != config.baseUrl || live.type != config.type) ""
                        else config.effectiveApiKey(providers.apiKey(config.id))
                    }
                },
                destination = { config ->
                    if (config.id == com.androidharness.app.llm.HarnessProvider.ID)
                        com.androidharness.app.llm.HarnessProvider.pool[config.model]?.baseUrl ?: config.baseUrl
                    else config.baseUrl
                },
                currentStallTimeoutMs = {
                    com.androidharness.app.agent.StreamRetrier.stallTimeoutMs(settings.settings.first().streamStallTimeoutSeconds)
                },
        )

    val engine: AgentEngine = AgentEngine(
        providerFactory = { routedProvider() },
        registry = registry,
        checkpointer = checkpoints,
        imageStore = images,
        linuxEnv = linuxEnv,
        shizuku = shizuku,
        skills = skills,
        resolveConfiguration = { configuration.load(it) },
        pluginHooks = pluginHooks,
        markBufferedToolCalls = { settings.markBufferedToolCalls(it) },
        markFileBlocksDeclined = { settings.markFileBlocksDeclined(it) },
        learnContextLimit = { key, tokens -> settings.learnContextLimit(key, tokens) },
        // Timings live in the same database as the chats, written after each call returns.
        recordToolTiming = { timing -> db.dao().insertToolTiming(timing) },
        todoStore = todoStore,
        repoMap = repoMap,
        cavemanSettings = { settings.settings.first().also { cavemanSettings.set(it); disabledSkills.set(it.disabledSkills) } },
        configuredSubagent = {
            com.androidharness.app.agent.SubagentConfiguration.configured(
                settings.settings.first(), providers.providers.first(), providers::apiKey,
            )?.let { connection ->
                com.androidharness.app.agent.SubagentConnection(
                    providers.resolveHarnessConfig(connection.config), connection.apiKey,
                )
            }
        },
        prepareGitHub = { github.refreshIfNeeded() },
        deviceAccess = deviceAccess,
        // app_test hands a built APK to Android's installer, which needs the app.
        appContext = appContext,
        universalMemory = memory,
        chatOnlyTools = listOf(com.androidharness.app.tools.ReadChatTextTool(sessions::messages),
            com.androidharness.app.tools.ReadScreenTool(),
            com.androidharness.app.tools.ViewChatImageTool(images),
            com.androidharness.app.tools.BrowserReadTool(browser),
            com.androidharness.app.tools.SearchChatsTool { query, fuzzy, limit, offset ->
                sessions.searchRecallMessages(query, fuzzy, limit, offset)
            }.apply { canAccess = ::canRecallChat },
            com.androidharness.app.tools.RecentChatsTool(sessions.sessions).apply { canAccess = ::canRecallChat },
            com.androidharness.app.tools.ReadChatSnippetTool(sessions::messages, sessions::session).apply { canAccess = ::canRecallChat },
            com.androidharness.app.tools.OfferCodeHandoffTool(),
            com.androidharness.app.tools.GitHubApiTool(fetchClient) { github.accessToken() },
            com.androidharness.app.tools.GitHubSearchTool(fetchClient) { github.accessToken() },
            com.androidharness.app.tools.GitHubFileTool(fetchClient) { github.accessToken() }) +
            // Resolved on each call: the manager is declared below.
            com.androidharness.app.tools.ReminderTools.all({ reminders }, { clockAlarms }),
        remindersEnabled = { settings.settings.first().chatRemindersEnabled },
        imageText = imageText,
        imageTextEnabled = { settings.settings.first().readImageText },
    )
    val runManager = com.androidharness.app.agent.RunManager(
        context = appContext,
        engine = engine,
        sessions = sessions,
        checkpoints = checkpoints,
        workspace = workspace,
        linuxEnv = linuxEnv,
        settings = settings,
        todoStore = todoStore,
        providers = providers,
        mcp = mcp,
        repoMap = repoMap,
        chatModels = chatModels,
        canRun = runtimePolicy::canRun,
    )
    val githubRepositories = com.androidharness.app.github.GitHubWorkspaces(this)
    val automation = com.androidharness.app.automation.AutomationManager(this)
    val reminders = com.androidharness.app.reminders.ReminderManager(appContext)
    val clockAlarms = com.androidharness.app.reminders.ClockAlarms(appContext)
    val projectDeletion = com.androidharness.app.workspace.ProjectDeletion(this)
    internal var telegram = com.androidharness.app.telegram.TelegramManager(this)
    val interactiveTerminal = com.androidharness.app.terminal.InteractiveTerminalManager(linuxEnv, runManager)
    val terminal = com.androidharness.app.data.TerminalManager(appContext, linuxEnv, shizuku, runManager, shellRouter, interactiveTerminal)
    val storage = com.androidharness.app.data.storage.StorageManager(this)
    val projectChecks = com.androidharness.app.data.ProjectCheckStore(appContext, terminal)

    /**
     * Applies a GitHub token change end-to-end: re-materialize the prefix
     * copies (token file + gitconfig rewrite), then redeploy the shell-tier
     * toolchain so the new auth is live without an app restart.
     */
    val nineRouter by lazy { com.androidharness.app.router.NineRouterManager(appContext, linuxEnv,
        runManager::acquireBackgroundKeepalive, runManager::releaseBackgroundKeepalive, providers, settings) }

    suspend fun refreshGitHubAuth() = linuxEnv.refreshGitHub(shizuku, strict = true)

    init {
        runtimePolicy.start(onBackgroundDisabled = {
            runManager.stopIfBackgroundDisabled()
            if (!runtimePolicy.canRun()) {
                // One unavailable device backend must not disable the policy observer.
                runCatching { telegram.suspendForBackground() }
                runCatching { ftpShare.stop() }
                runCatching { terminal.stopTerminal() }
                runCatching { backgroundProcesses.killAll() }
                AgentService.stop(appContext)
            }
        }, onAvailable = { telegram.restoreIfEnabled() })
        // models.dev thinking-capability catalog: serve the cached copy
        // synchronously, then refresh in the background (daily cadence).
        com.androidharness.app.llm.ModelsDev.load(appContext)
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            combine(settings.settings, providers.providers) { saved, available -> saved to available.map { it.id }.toSet() }
                .collect { (saved, availableIds) ->
                    val selected = listOf(saved.activeProviderId, saved.planningProviderId, saved.executionProviderId, saved.subagentProviderId, saved.assistantProviderId)
                    if (selected.any { it != null && (com.androidharness.app.local.LocalModelCatalog.isLocal(it) || com.androidharness.app.chatgpt.ChatGptProtocol.isProvider(it)) && it !in availableIds }) {
                        settings.clearMissingLocalProviderSelections(availableIds)
                    }
                }
        }
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // Chats that held several workspaces before projects existed each move into a project of their own.
            runCatching { workspace.adoptUnfiledChats() }
        }
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // Learned wire per Harness model (chat vs anthropic vs responses),
            // persisted by the first-request probe; mirrored into memory so
            // every request path reads it synchronously.
            providers.harnessWires.collect { com.androidharness.app.llm.HarnessProvider.pins = it }
        }
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // Restore routes before fetching; failed refreshes leave the cache intact.
            providers.providers.first()
            when (val result = com.androidharness.app.llm.ModelCatalog.listModels(
                com.androidharness.app.llm.HarnessProvider.config,
                com.androidharness.app.llm.HarnessProvider.KEYLESS,
            )) {
                is com.androidharness.app.llm.ModelCatalog.Result.Models ->
                    providers.saveCatalog(com.androidharness.app.llm.HarnessProvider.ID, result.models)
                is com.androidharness.app.llm.ModelCatalog.Result.Failed -> Unit
            }
        }
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            com.androidharness.app.llm.ModelsDev.refresh(appContext)
        }
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            settings.settings.collect {
                disabledSkills.set(it.disabledSkills)
                cavemanSettings.set(it)
                // The search key store moved to per-provider slots; attribute
                // the pre-split key to whichever provider was active first.
                if (searchKeyMigrated.compareAndSet(false, true)) {
                    keys.migrateLegacySearchKey(it.webSearchProvider)
                }
                webSearchProvider.set(it.webSearchProvider)
                disabledSearchProviders.set(it.disabledSearchProviders)
            }
        }
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            workspace.current.collect { fs ->
                projectSkillsDir = fs.shellRoot?.resolve(".harness/skills")
            }
        }
        // Regenerate the linker shims the moment the environment is ready: an
        // older format (broken argv[0] for coreutils applets) must not survive
        // an app update, and the header check makes this a no-op when current.
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            linuxEnv.state.collect {
                if (it is com.androidharness.app.data.env.EnvState.Ready) linuxEnv.ensureShims()
            }
        }
        // Eagerly deploy the shell-user toolchain copy the moment both the
        // Linux environment and Shizuku are ready, so every tier works from
        // the first command (foreground shell, background spawn, terminal).
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // include serviceState so a retry fires once the user service binds
            combine(linuxEnv.state, shizuku.state, shizuku.serviceState) { e, s, v -> Triple(e, s, v) }
                .collect { (e, s, v) ->
                    if (e is com.androidharness.app.data.env.EnvState.Ready &&
                        s == com.androidharness.app.data.env.ShizukuState.GRANTED &&
                        v.isReady
                    ) {
                        linuxEnv.ensureShellDeploy(shizuku)
                    }
                }
        }
        // Self-heal prefixes installed by older builds: relink dangling
        // termux-absolute symlinks, rewrite Termux shebangs, resume installs
        // that were interrupted and reinstall packages whose binaries
        // vanished. Silent when the prefix is already healthy; network
        // failures never demote a Ready environment (retried next launch).
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val repaired = linuxEnv.repairIfNeeded()
            // A repair changes prefix content (reinstalled pip, rewritten
            // shebangs) without necessarily changing the package-set hash, and
            // StateFlow conflates the unchanged Ready state so the deploy
            // collector above never re-fires, re-stage the shell-tier copy
            // explicitly so it picks the fixes up.
            if (repaired != null &&
                shizuku.state.value == com.androidharness.app.data.env.ShizukuState.GRANTED &&
                shizuku.serviceState.value.isReady
            ) {
                linuxEnv.ensureShellDeploy(shizuku)
            }
        }
    }
}
