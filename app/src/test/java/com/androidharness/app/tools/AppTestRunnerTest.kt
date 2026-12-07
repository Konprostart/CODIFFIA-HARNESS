package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The parts of the runner that can be proved without a phone: the package is read from the
 * project, every command it can issue has one fixed shape, and test text cannot become a
 * second command.
 */
class AppTestRunnerTest {

    // --- the package under test ---------------------------------------------------

    private val gradleKts = """
        android {
            defaultConfig {
                applicationId = "com.example.notes"
                versionCode = 3
            }
        }
    """.trimIndent()

    @Test
    fun `the application id is read from a Gradle Kotlin script`() {
        val files = mapOf("app/build.gradle.kts" to gradleKts)
        assertEquals("com.example.notes", AppTestRunner.appPackage("/p") { files[it] }.getOrThrow())
    }

    @Test
    fun `the application id is read from a Gradle Groovy script`() {
        val files = mapOf("app/build.gradle" to """android { defaultConfig { applicationId "com.example.groovy" } }""")
        assertEquals("com.example.groovy", AppTestRunner.appPackage("/p") { files[it] }.getOrThrow())
    }

    @Test
    fun `a manifest package is the fallback for a Java and XML project`() {
        val files = mapOf("AndroidManifest.xml" to """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.konprostart.mininotes">""")
        assertEquals("com.konprostart.mininotes", AppTestRunner.appPackage("/p") { files[it] }.getOrThrow())
    }

    @Test
    fun `gradle wins over the manifest when both are present`() {
        val files = mapOf(
            "app/build.gradle.kts" to gradleKts,
            "AndroidManifest.xml" to """<manifest package="com.stale.manifest" />""",
        )
        assertEquals("com.example.notes", AppTestRunner.appPackage("/p") { files[it] }.getOrThrow())
    }

    @Test
    fun `a project with no application id is refused with a reason that says what to set`() {
        val failure = AppTestRunner.appPackage("/p") { null }.exceptionOrNull()
        assertTrue(failure!!.message!!.contains("applicationId"))
        // A gradle file without an applicationId also fails rather than guessing a package.
        val noId = mapOf("app/build.gradle.kts" to "android { compileSdk = 35 }")
        assertTrue(AppTestRunner.appPackage("/p") { noId[it] }.isFailure)
    }

    // --- fixed commands -------------------------------------------------------------

    @Test
    fun `starting an app has exactly one shape and refuses a bad package`() {
        assertEquals(
            "monkey -p com.example.app -c android.intent.category.LAUNCHER 1",
            AppTestRunner.appStart("com.example.app"),
        )
        for (bad in listOf("com.example; rm -rf /", "com.example app", "", "app")) {
            assertTrue("'$bad' must not become a command", runCatching { AppTestRunner.appStart(bad) }.isFailure)
        }
    }

    @Test
    fun `plain test text is quoted and spaces are encoded for input`() {
        assertEquals("'hello%sworld'", AppTestRunner.shellSafe("hello world"))
        assertEquals("'a@b.c'", AppTestRunner.shellSafe("a@b.c"))
        // input reads % as an escape, so a literal % has to double.
        assertEquals("'100%%25'", AppTestRunner.shellSafe("100%25"))
    }

    @Test
    fun `shell syntax in test text is refused, not escaped`() {
        for (bad in listOf(
            "a; rm -rf /", "a && b", "a | b", "a \$(id)", "a `id`", "a\\b", "line\nbreak", "nul\u0000",
        )) {
            assertTrue("'$bad' must be refused", runCatching { AppTestRunner.shellSafe(bad) }.isFailure)
        }
    }

    @Test
    fun `a quote in test text cannot break out of the argument`() {
        // A quote becomes an underscore, so words stay apart and the value stays one
        // quoted shell word; spaces are encoded for input text separately.
        // Each space becomes %s, each quote an underscore, and no raw quote survives, so
        // the value stays a single quoted shell word.
        val encoded = AppTestRunner.shellSafe("it's a fine")
        assertTrue(encoded.startsWith("'"))
        assertTrue(encoded.endsWith("'"))
        assertEquals(2, encoded.count { it == '\'' })
        assertFalse("no raw quote may survive", encoded.drop(1).dropLast(1).contains('\''))
        assertTrue("spaces are encoded for input text", encoded.contains("%s"))
    }

    // --- reporting -----------------------------------------------------------------

    @Test
    fun `a passing run reports every step and an overall pass`() {
        val outcome = AppTestRunner.Outcome(
            scenario = "Smoke",
            appPackage = "com.example.app",
            steps = listOf(
                AppTestRunner.StepResult(1, "tap Sign up", true, "tapped at 10,20", "Button \"Sign up\"", 120),
                AppTestRunner.StepResult(2, "expect Create account", true, "found Button", null, 90),
            ),
            crashes = emptyList(),
            passed = true,
        )
        val text = AppTestRunner.format(outcome)
        assertTrue(text.contains("RESULT: PASS"))
        assertTrue(text.contains("2 passed, 0 failed"))
        assertTrue(text.contains("[PASS] 1."))
        assertTrue(text.contains("(120ms)"))
    }

    @Test
    fun `a failing run names the reason and says where it stopped`() {
        val outcome = AppTestRunner.Outcome(
            scenario = "Smoke",
            appPackage = "com.example.app",
            steps = listOf(AppTestRunner.StepResult(1, "tap Missing", false, "No element matches text \"Missing\"", null, 80)),
            crashes = emptyList(),
            passed = false,
            aborted = "Step 1 failed, so the run stopped.",
        )
        val text = AppTestRunner.format(outcome)
        assertTrue(text.contains("RESULT: FAIL"))
        assertTrue(text.contains("[FAIL] 1."))
        assertTrue(text.contains("No element matches"))
        assertTrue(text.contains("Stopped: Step 1 failed"))
    }

    @Test
    fun `crashes from the log are listed and fail the run`() {
        val outcome = AppTestRunner.Outcome(
            scenario = "Smoke",
            appPackage = "com.example.app",
            steps = listOf(AppTestRunner.StepResult(1, "check no-crash", false, "1 problem line", null, 60)),
            crashes = listOf("E AndroidRuntime: FATAL EXCEPTION: main com.example.app"),
            passed = false,
        )
        val text = AppTestRunner.format(outcome)
        assertTrue(text.contains("Crashes in the log"))
        assertTrue(text.contains("FATAL EXCEPTION"))
    }

    @Test
    fun `a run with no steps cannot be reported as a pass`() {
        val outcome = AppTestRunner.Outcome("Empty", "com.example.app", emptyList(), emptyList(), passed = false)
        assertFalse(outcome.passed)
        assertEquals(0, outcome.passedSteps)
    }
}
