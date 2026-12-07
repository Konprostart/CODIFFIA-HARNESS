package com.androidharness.app.tools

import com.androidharness.app.data.env.DeviceAccessManager
import com.androidharness.app.data.env.ShellTierRouter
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
) : Tool {
    override val name = "app_test"
    override val description =
        "Run a saved test scenario against the app built from this project, using the phone's own " +
            "accessibility tree and input. The scenario is a JSON file in .harness/tests; the package under " +
            "test is read from the project's Gradle or manifest file, never from the scenario. Steps are tap, " +
            "type, expect, wait and check no-crash; each reports PASS or FAIL with the element it used. A " +
            "failed step stops the run, and the report lists crashes from the log. Use it after installing a " +
            "build, and run it again after a fix. It never edits project source."

    override val parametersSchema = Schema.obj(
        mapOf(
            "test" to Schema.string("Scenario file under .harness/tests, with or without .json."),
            "open_app" to Schema.string("Pass \"false\" to keep the current screen instead of restarting the app (default true)."),
            "save_report" to Schema.string("Pass \"false\" to skip writing the report into .harness/tests/reports (default true)."),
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

        val outcome = AppTestRunner.run(scenario, router, root, openApp)
        val report = AppTestRunner.format(outcome)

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
}
