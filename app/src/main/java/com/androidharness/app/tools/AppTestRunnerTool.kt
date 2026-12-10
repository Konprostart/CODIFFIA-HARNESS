package com.androidharness.app.tools

import com.androidharness.app.core.install.AppTestInstall
import com.androidharness.app.core.install.PendingInstall
import com.androidharness.app.data.env.DeviceAccessManager
import com.androidharness.app.data.env.ShellTierRouter
import com.androidharness.app.data.apks.ApkInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Runs a saved test scenario against the app built from the active project.
 *
 * The tool is a harness, not a shell: every command it issues is one of four fixed shapes
 * built from integers and from data that passed validation, so there is nothing here for a
 * script to inject. Opening the app, snapping the tree, tapping a centre, typing into the
 * focused field and reading the log for crashes — that is the whole vocabulary.
 *
 * The package under test is never taken from the model: it is read from the project's own
 * Gradle or manifest file by [appPackage], so a scenario cannot aim the runner at someone
 * else's app. The approval card, the device gate and the shell policy all stay in the path
 * they already are, because every command goes through [ShellTierRouter.run].
 */
object AppTestRunner {

    /** One step's outcome, with enough detail that a failure can be acted on. */
    data class StepResult(
        val index: Int,
        val label: String,
        val passed: Boolean,
        val detail: String,
        val element: String? = null,
        val elapsedMs: Long,
    )

    data class Outcome(
        val scenario: String,
        val appPackage: String,
        val steps: List<StepResult>,
        /** Crash, ANR or exception lines found by the existing log reader. */
        val crashes: List<String>,
        /** True when every step passed and nothing crashed. */
        val passed: Boolean,
        /** Why the run stopped early, when it did. */
        val aborted: String? = null,
    ) {
        val passedSteps get() = steps.count { it.passed }
        val failedSteps get() = steps.count { !it.passed }
    }

    /**
     * The application id of the project in [root], or the reason there is none.
     *
     * Gradle first, because it is what a build actually uses; the manifest is the fallback
     * for the Java/XML projects CODIFFIA can build directly. Nothing is executed: two
     * files are read.
     */
    fun appPackage(root: String, read: (String) -> String?): Result<String> {
        val gradle = listOf("app/build.gradle.kts", "app/build.gradle", "build.gradle.kts", "build.gradle")
            .firstNotNullOfOrNull { path -> read(path)?.let { path to it } }
        if (gradle != null) {
            val (_, text) = gradle
            val match = Regex("applicationId\\s*=?\\s*[\"']([A-Za-z][A-Za-z0-9_.]+)[\"']").find(text)
                ?: Regex("packageName\\s*=?\\s*[\"']([A-Za-z][A-Za-z0-9_.]+)[\"']").find(text)
            match?.groupValues?.get(1)?.let { return Result.success(it) }
        }
        val manifest = listOf("AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
            .firstNotNullOfOrNull { path -> read(path)?.let { path to it } }
        if (manifest != null) {
            val match = Regex("package\\s*=\\s*[\"']([A-Za-z][A-Za-z0-9_.]+)[\"']").find(manifest.second)
            match?.groupValues?.get(1)?.let { return Result.success(it) }
        }
        return Result.failure(
            IllegalStateException(
                "This project does not declare an application id in app/build.gradle(.kts) or AndroidManifest.xml, " +
                    "so there is no app to test. Set applicationId first.",
            ),
        )
    }

    /**
     * Runs [scenario]. Each step is reported even when it fails, and a failed tap or
     * expectation stops the run: continuing after a wrong screen only produces noise.
     */
    suspend fun run(
        scenario: AppTestScript.Scenario,
        router: ShellTierRouter,
        cwd: File,
        openApp: Boolean = true,
        onStep: (StepResult) -> Unit = {},
    ): Outcome = withContext(Dispatchers.IO) {
        val results = mutableListOf<StepResult>()
        var aborted: String? = null

        suspend fun emit(result: StepResult) {
            results += result
            onStep(result)
        }

        if (openApp) {
            // Start from a known screen: a stale activity from an earlier run makes every
            // later assertion depend on luck.
            router.run(appStart(scenario.appPackage), cwd, 20_000, 2_000)
            settle(router, cwd, 1_200)
        }

        for ((index, step) in scenario.steps.withIndex()) {
            val started = System.nanoTime()
            fun elapsed() = (System.nanoTime() - started) / 1_000_000
            try {
                when (step) {
                    is AppTestScript.Step.Wait -> {
                        settle(router, cwd, step.ms.toLong())
                        emit(StepResult(index + 1, step.label, true, "waited ${step.ms}ms", null, elapsed()))
                    }
                    is AppTestScript.Step.Tap -> {
                        val snapshot = snapshot(router, cwd)
                        val node = AppTestScript.find(snapshot, step.target).getOrElse { throw it }
                        if (!node.enabled) throw IllegalStateException("${step.target} is on screen but disabled.")
                        val (x, y) = node.left + node.width / 2 to node.top + node.height / 2
                        router.run("input tap ${x.coerceAtLeast(0)} ${y.coerceAtLeast(0)}", cwd, 10_000, 1_000)
                        settle(router, cwd, 350)
                        emit(StepResult(index + 1, step.label, true, "tapped at $x,$y", UiSnapshot.line(node), elapsed()))
                    }
                    is AppTestScript.Step.Type -> {
                        val snapshot = snapshot(router, cwd)
                        val node = AppTestScript.find(snapshot, step.field).getOrElse { throw it }
                        if (!node.enabled) throw IllegalStateException("${step.field} is on screen but disabled.")
                        val (x, y) = node.left + node.width / 2 to node.top + node.height / 2
                        router.run("input tap ${x.coerceAtLeast(0)} ${y.coerceAtLeast(0)}", cwd, 10_000, 1_000)
                        settle(router, cwd, 250)
                        router.run("input text ${shellSafe(step.text)}", cwd, 10_000, 1_000)
                        settle(router, cwd, 350)
                        emit(
                            StepResult(
                                index + 1, step.label, true,
                                "typed ${step.text.length} characters into ${node.label ?: node.id ?: node.type}",
                                UiSnapshot.line(node), elapsed(),
                            ),
                        )
                    }
                    is AppTestScript.Step.Expect -> {
                        val snapshot = snapshot(router, cwd)
                        val node = AppTestScript.find(snapshot, step.target).getOrElse { throw it }
                        emit(StepResult(index + 1, step.label, true, "found ${node.type}", UiSnapshot.line(node), elapsed()))
                    }
                    AppTestScript.Step.NoCrash -> {
                        val crashes = readCrashes(router, cwd, scenario.appPackage)
                        if (crashes.isEmpty()) {
                            emit(StepResult(index + 1, step.label, true, "no crash, ANR or exception in the log", null, elapsed()))
                        } else {
                            emit(
                                StepResult(
                                    index + 1, step.label, false,
                                    "${crashes.size} problem line(s) in the log", crashes.first(), elapsed(),
                                ),
                            )
                            aborted = "The app crashed; later steps cannot be trusted."
                            break
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                emit(StepResult(index + 1, step.label, false, e.message ?: e.javaClass.simpleName, null, elapsed()))
                aborted = "Step ${index + 1} failed, so the run stopped before the screen could diverge further."
                break
            }
        }

        val crashes = readCrashes(router, cwd, scenario.appPackage)
        val passed = aborted == null && results.isNotEmpty() && results.all { it.passed } && crashes.isEmpty()
        Outcome(scenario.name, scenario.appPackage, results, crashes, passed, aborted)
    }

    // --- fixed commands -------------------------------------------------------------

    /** One shape only: the package is validated, so nothing else can reach this string. */
    internal fun appStart(appPackage: String): String {
        require(appPackage.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))) {
            "Refusing to start an app with an unusable package name."
        }
        return "monkey -p $appPackage -c android.intent.category.LAUNCHER 1"
    }

    /**
     * `input text` takes one argument, so the value is escaped for the shell and then for
     * `input` itself, which reads `%s` as a space. Reserved characters are refused rather
     * than escaped, because a test value does not need them and a wrong escape could turn
     * into a second command.
     */
    internal fun shellSafe(text: String): String {
        require(text.none { it == '\n' || it == '\r' || it == '\u0000' }) { "Test text cannot contain a line break." }
        require(';' !in text && '&' !in text && '|' !in text && '$' !in text && '`' !in text && '\\' !in text) {
            "Test text cannot contain shell syntax (; & | \$ ` \\). Use plain words, digits and @._-"
        }
        // A quote becomes nothing, which could glue two words together ("it's a" would
        // type "its a"); replacing it with an underscore keeps the words apart.
        val encoded = text.replace("%", "%%").replace(" ", "%s").replace("'", "_")
        return "'" + encoded + "'"
    }

    private suspend fun snapshot(router: ShellTierRouter, cwd: File): UiSnapshot.Snapshot {
        val result = router.run("uiautomator dump /dev/tty", cwd, 20_000, 400_000)
        return UiSnapshot.parse(result.rawOutput)
    }

    /** A short pause, so the screen can repaint before the next dump. */
    private suspend fun settle(router: ShellTierRouter, cwd: File, ms: Long) {
        if (ms <= 0) return
        router.run("sleep ${(ms / 1000.0).coerceIn(0.0, 5.0)}", cwd, (ms + 2_000).toInt(), 200)
    }

    /** Crash, ANR and uncaught-exception lines for this package, via the existing reader. */
    private suspend fun readCrashes(router: ShellTierRouter, cwd: File, appPackage: String): List<String> {
        val since = System.currentTimeMillis() - 60_000
        val result = router.run(
            "logcat -d -t 400 --pid=$(pidof $appPackage 2>/dev/null | awk '{print $1}') " +
                "2>/dev/null | grep -E 'FATAL EXCEPTION|ANR in|AndroidRuntime.*Exception' | head -20",
            cwd, 15_000, 20_000,
        )
        return result.rawOutput.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && appPackage in it }
            .take(10)
            .toList()
    }

    // --- report ----------------------------------------------------------------------

    /** The report the model reads and the project keeps. */
    fun format(outcome: Outcome): String = buildString {
        append("Test \"").append(outcome.scenario).append("\" on ").append(outcome.appPackage).append('\n')
        append(if (outcome.passed) "RESULT: PASS" else "RESULT: FAIL").append(" - ")
        append(outcome.passedSteps).append(" passed, ").append(outcome.failedSteps).append(" failed")
        append(" of ").append(outcome.steps.size).append(" step(s)\n\n")
        for (step in outcome.steps) {
            append(if (step.passed) "[PASS] " else "[FAIL] ")
            append(step.index).append(". ").append(step.label)
            append(" (").append(step.elapsedMs).append("ms)\n")
            append("       ").append(step.detail).append('\n')
        }
        outcome.aborted?.let { append("\nStopped: ").append(it).append('\n') }
        if (outcome.crashes.isNotEmpty()) {
            append("\nCrashes in the log:\n")
            outcome.crashes.forEach { append("  ").append(it.take(160)).append('\n') }
        }
        append("\nRun the same scenario again after a fix to compare.")
    }.trimEnd()
}

/**
 * Runs a saved scenario against the app of the active project.
 *
 * The scenario lives in the project at `.harness/tests/<name>.json`; it is read, validated
 * and executed, and the report is written back under `.harness/tests/reports/`. Nothing else
 * in the project is touched: no source file is edited, and a report is data a person can
 * delete.
 */
class AppTestRunnerTool(
    private val router: ShellTierRouter,
    private val deviceAccess: DeviceAccessManager? = null,
    /** Injected so a unit test can record the hand-off instead of opening a system screen. */
    private val apkInstaller: ApkInstallGateway? = null,
) : Tool {
    override val name = "app_test"
    override val description =
        "Run a saved test scenario against the app built from this project, using the phone's own " +
            "accessibility tree and input. The scenario is a JSON file in .harness/tests; the package under " +
            "test is read from the project's Gradle or manifest file, never from the scenario. Steps are tap, " +
            "type, expect, wait and check no-crash; each reports PASS or FAIL with the element it used. A " +
            "failed step stops the run, and the report lists crashes from the log. Use it after installing a " +
            "build, and run it again after a fix. Give install_apk to install that build through Android's package " +
            "installer first: the user confirms the system prompt, nothing is installed silently, and the scenario " +
            "only starts once the phone reports the version that was installed. It never edits project source."

    override val parametersSchema = Schema.obj(
        mapOf(
            "test" to Schema.string("Scenario file under .harness/tests, with or without .json."),
            "open_app" to Schema.string("Pass \"false\" to keep the current screen instead of restarting the app (default true)."),
            "save_report" to Schema.string("Pass \"false\" to skip writing the report into .harness/tests/reports (default true)."),
            "install_confirmed" to Schema.string(
                "Only with install_apk, on the second call: \"true\" once you tapped Install on Android's screen, " +
                    "or \"skip\" if you cancelled. Omit it to open the installer.",
            ),
            "install_apk" to Schema.string(
                "APK to install first, as a path inside the project (for example app/build/outputs/apk/debug/app-debug.apk " +
                    "or .harness/apk/1.0-1/debug/app.apk). Without it the scenario runs against what is already installed. " +
                    "The install always goes through Android's own installer, which the user confirms on screen; " +
                    "the run continues only after the phone reports the new version, and each session confirms once.",
            ),
        ),
        required = listOf("test"),
    )

    override val isReadOnly = false

    override fun isAvailable(ctx: ToolContext): Boolean = deviceAccess != null

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val requested = args["test"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: throw ToolFailure("Missing required argument: test")
        val root = ctx.workspace.shellRoot
            ?: throw ToolFailure("This workspace has no filesystem path, so the app cannot be tested here.")
        val openApp = args["open_app"]?.jsonPrimitive?.booleanOrNull ?: true
        val saveReport = args["save_report"]?.jsonPrimitive?.booleanOrNull ?: true
        val installRequested = args["install_apk"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val confirmState = when (args["install_confirmed"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()) {
            "true", "yes", "done" -> ConfirmState.CONFIRMED
            "skip", "cancel", "cancelled", "canceled" -> ConfirmState.SKIPPED
            else -> if (installRequested != null) ConfirmState.ASKED else ConfirmState.NONE
        }

        // The scenario path stays inside the project's own tests folder.
        val name = requested.removeSuffix(".json").substringAfterLast('/')
        if (name.isEmpty() || name.contains("..") || '/' in name) throw ToolFailure("Give a scenario name from .harness/tests.")
        val scenarioPath = ".harness/tests/$name.json"
        val raw = ctx.workspace.resolve(scenarioPath)
        if (!raw.exists) {
            throw ToolFailure("No scenario at $scenarioPath. Write one first; app_test only runs saved tests.")
        }
        val text = runCatching { raw.readText() }.getOrElse { throw ToolFailure("Could not read $scenarioPath: ${it.message}") }

        val appPackage = AppTestRunner.appPackage(root.path) { path ->
            val node = ctx.workspace.resolve(path)
            if (node.exists && node.isFile) runCatching { node.readText() }.getOrNull() else null
        }.getOrElse { throw ToolFailure(it.message ?: "No application id found in this project.") }

        val scenario = AppTestScript.parse(text, appPackage).getOrElse {
            throw ToolFailure("${scenarioPath} is not a valid scenario: ${it.message}")
        }

        // An install comes before any step: a scenario against a build that was never installed
        // tests the previous app, which is the mistake this option exists to prevent.
        val installNote = when (confirmState) {
            ConfirmState.ASKED -> {
                val plan = planInstall(requireNotNull(installRequested), ctx, appPackage)
                // The system installer is opened for the person; this app is not installing it.
                val gateway = apkInstaller ?: SystemApkInstallGateway
                if (!gateway.start(contextOf(ctx), plan)) {
                    throw ToolFailure(
                        "No installer screen could be opened for ${plan.apk.name}. Install it from " +
                            "Files > APK, or check that Android's package installer has not been disabled.",
                    )
                }
                // Survives the app being killed while the person is on the installer screen.
                runCatching { PendingInstall.remember(contextOf(ctx), plan) }
                return ToolResult(false, waitingReport(plan))
            }
            ConfirmState.CONFIRMED -> {
                // The person said they installed it. The phone is asked, not believed.
                val version = installedVersion(router, root, appPackage)
                    ?: throw ToolFailure("$appPackage is still not installed, so there is nothing to test yet. If Android showed an error, fix that first.")
                "Installed: $appPackage versionCode $version (read back from the phone).\n\n"
            }
            ConfirmState.SKIPPED, ConfirmState.NONE -> null
        }
        runCatching { ctx.appContext?.let { PendingInstall.clear(it) } }

        val outcome = AppTestRunner.run(scenario, router, root, openApp)
        val report = installNote + AppTestRunner.format(outcome)

        if (saveReport) {
            runCatching {
                val folder = ctx.workspace.resolve(".harness/tests/reports")
                if (!folder.exists) folder.mkdirs()
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
                ctx.workspace.resolve(".harness/tests/reports/$name-$stamp.md").writeText(report + "\n")
            }
        }

        return ToolResult(outcome.passed, report)
    }

    /** The APK to install: a path inside the project, checked before the installer opens. */
    private fun planInstall(
        requested: String,
        ctx: ToolContext,
        projectPackage: String,
    ): ApkInstaller.Plan {
        if (requested.contains("..")) throw ToolFailure("Give the APK path inside the project, without '..'.")
        val file = runCatching { ctx.workspace.shellRoot?.let { File(it, requested) } }.getOrNull()
            ?: throw ToolFailure("This workspace has no filesystem path, so the APK cannot be installed from it.")
        val context = contextOf(ctx)
        when (val plan = ApkInstaller.plan(file, context.packageManager, ApkInstaller.canRequestInstall(context))) {
            is ApkInstaller.Result.Refused -> throw ToolFailure(plan.reason)
            is ApkInstaller.Result.Ready -> {
                ApkInstaller.check(plan.plan)?.let { throw ToolFailure(it) }
                // A build of this project, or a deliberate install elsewhere: either way the
                // project's own id is the one the scenario asserts against, so they must agree.
                if (plan.plan.packageName != projectPackage) {
                    throw ToolFailure(
                        "${file.name} declares ${plan.plan.packageName}, but this project's application id is " +
                            "$projectPackage. Installing it would test a different app.",
                    )
                }
                return plan.plan
            }
        }
    }

    private fun contextOf(ctx: ToolContext): android.content.Context =
        ctx.appContext ?: throw ToolFailure("The app context is unavailable, so the installer cannot be opened.")

    /** The version code the phone reports for [appPackage], or null when it is not installed. */
    private suspend fun installedVersion(router: ShellTierRouter, root: File, appPackage: String): Long? {
        val result = router.run("dumpsys package $appPackage", root, 15_000, 60_000)
        val match = Regex("versionCode=(\\d+)").find(result.rawOutput) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    private fun waitingReport(plan: ApkInstaller.Plan): String = buildString {
        append("NOT RUN - waiting for you to confirm the install.\n\n")
        append(ApkInstaller.describe(plan)).append('\n')
        append("Android's package installer is open. It is the system screen, not this app: the install happens\n")
        append("only when you tap Install there, and nothing changes if you cancel.\n\n")
        append("When the screen closes, run app_test again with the same arguments for one of these:\n")
        append("  \"install_confirmed\": \"true\"   you tapped Install: the run continues after checking the phone\n")
        append("  \"install_confirmed\": \"skip\"    you cancelled or changed your mind: the run uses what is installed\n")
    }.trimEnd()

    /** How the install step stands for this call. */
    private enum class ConfirmState { NONE, ASKED, CONFIRMED, SKIPPED }
}

/**
 * The one action `app_test` takes on the phone for an install: open Android's own installer.
 *
 * It is an interface so the decision (what to install, whether the install can be offered)
 * can be tested without a device, and so nothing in the test path can install silently: the
 * only implementation starts a system activity that the person must confirm.
 */
interface ApkInstallGateway {
    /** Opens the system installer for [plan]. Returns false when no installer activity is available. */
    fun start(context: android.content.Context, plan: ApkInstaller.Plan): Boolean
}

/** The real gateway: [ApkInstaller.start], with its exceptions turned into a false. */
object SystemApkInstallGateway : ApkInstallGateway {
    override fun start(context: android.content.Context, plan: ApkInstaller.Plan): Boolean =
        runCatching { ApkInstaller.start(context, plan); true }.getOrDefault(false)
}
