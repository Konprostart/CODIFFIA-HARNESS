package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The test-scenario format.
 *
 * A scenario is data a person writes once and re-runs after every fix, so a silently
 * ignored step or a guess between two matching elements would make the whole feature lie.
 * These cases pin the strictness and the limits that keep a scenario from becoming a
 * script.
 */
class AppTestScriptTest {

    private val pkg = "com.example.app"

    private fun steps(vararg steps: String) = """{"name":"t","steps":[${steps.joinToString(",")}]}"""

    // --- valid scenarios ---------------------------------------------------------

    @Test
    fun `a complete scenario parses into typed steps`() {
        val script = """
            {"name": "Sign up", "steps": [
              {"tap": "Sign up"},
              {"type": {"id": "email"}, "text": "a@b.c"},
              {"expect": {"label": "Create account"}},
              {"wait": 400},
              {"check": "no-crash"}
            ]}
        """.trimIndent()
        val scenario = AppTestScript.parse(script, pkg).getOrThrow()
        assertEquals("Sign up", scenario.name)
        assertEquals(pkg, scenario.appPackage)
        assertEquals(5, scenario.steps.size)
        assertTrue(scenario.steps[0] is AppTestScript.Step.Tap)
        assertTrue(scenario.steps[1] is AppTestScript.Step.Type)
        assertTrue(scenario.steps[2] is AppTestScript.Step.Expect)
        assertTrue(scenario.steps[3] is AppTestScript.Step.Wait)
        assertEquals(AppTestScript.Step.NoCrash, scenario.steps[4])
    }

    @Test
    fun `a bare word is a text selector and an object names id or label`() {
        val scenario = AppTestScript.parse(
            steps("""{"tap": "Save"}""", """{"tap": {"id": "save"}}""", """{"tap": {"label": "Save note"}}"""),
            pkg,
        ).getOrThrow()
        val targets = scenario.steps.map { (it as AppTestScript.Step.Tap).target }
        assertEquals(AppTestScript.Selector.TEXT, targets[0].by)
        assertEquals(AppTestScript.Selector.ID, targets[1].by)
        assertEquals(AppTestScript.Selector.LABEL, targets[2].by)
        assertEquals("save", targets[1].value)
    }

    @Test
    fun `a scenario without a name still parses`() {
        val scenario = AppTestScript.parse("""{"steps":[{"wait":0}]}""", pkg).getOrThrow()
        assertEquals("Untitled test", scenario.name)
    }

    // --- refused scenarios -------------------------------------------------------

    @Test
    fun `empty and non-object scripts are refused`() {
        assertTrue(AppTestScript.parse(null, pkg).isFailure)
        assertTrue(AppTestScript.parse("   ", pkg).isFailure)
        assertTrue(AppTestScript.parse("[]", pkg).isFailure)
        assertTrue(AppTestScript.parse("not json", pkg).isFailure)
    }

    @Test
    fun `a project without a usable application id is refused`() {
        for (bad in listOf("", "nodots", "1abc.def", "com..app", "com.app-1")) {
            val result = AppTestScript.parse(steps("""{"wait":0}"""), bad)
            assertTrue("'$bad' must be refused", result.isFailure)
            assertTrue(result.exceptionOrNull()!!.message!!.contains("application id"))
        }
    }

    @Test
    fun `a missing steps array or an empty one is refused`() {
        assertTrue(AppTestScript.parse("""{"name":"x"}""", pkg).isFailure)
        assertTrue(AppTestScript.parse("""{"name":"x","steps":[]}""", pkg).isFailure)
    }

    @Test
    fun `an unknown step kind is refused, never skipped`() {
        val result = AppTestScript.parse(steps("""{"swipe": "left"}"""), pkg)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("no step kind"))
    }

    @Test
    fun `two kinds in one step is a guess and is refused`() {
        val result = AppTestScript.parse(steps("""{"tap": "Save", "wait": 100}"""), pkg)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("more than one step kind"))
    }

    @Test
    fun `two selectors for one element is refused`() {
        val result = AppTestScript.parse(steps("""{"tap": {"id": "a", "text": "b"}}"""), pkg)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("more than one selector"))
    }

    @Test
    fun `an empty selector is refused`() {
        assertTrue(AppTestScript.parse(steps("""{"tap": ""}"""), pkg).isFailure)
        assertTrue(AppTestScript.parse(steps("""{"tap": {"id": ""}}"""), pkg).isFailure)
        assertTrue(AppTestScript.parse(steps("""{"tap": {"other": "x"}}"""), pkg).isFailure)
    }

    @Test
    fun `type needs text and refuses a very long value`() {
        assertTrue(AppTestScript.parse(steps("""{"type": "Email"}"""), pkg).isFailure)
        val long = "x".repeat(AppTestScript.MAX_TEXT_CHARS + 1)
        assertTrue(AppTestScript.parse(steps("""{"type": "Email", "text": "$long"}"""), pkg).isFailure)
    }

    @Test
    fun `wait must be a whole number within the allowed range`() {
        assertTrue(AppTestScript.parse(steps("""{"wait": 400}"""), pkg).isSuccess)
        assertTrue(AppTestScript.parse(steps("""{"wait": 0}"""), pkg).isSuccess)
        assertTrue(AppTestScript.parse(steps("""{"wait": -1}"""), pkg).isFailure)
        assertTrue(AppTestScript.parse(steps("""{"wait": ${AppTestScript.MAX_WAIT_MS + 1}}"""), pkg).isFailure)
        assertTrue(AppTestScript.parse(steps("""{"wait": "soon"}"""), pkg).isFailure)
        assertTrue(AppTestScript.parse(steps("""{"wait": 1.5}"""), pkg).isFailure)
    }

    @Test
    fun `the only check is no-crash`() {
        assertTrue(AppTestScript.parse(steps("""{"check": "no-crash"}"""), pkg).isSuccess)
        assertTrue(AppTestScript.parse(steps("""{"check": "everything"}"""), pkg).isFailure)
        assertTrue(AppTestScript.parse(steps("""{"check": ""}"""), pkg).isFailure)
    }

    @Test
    fun `a step count above the limit is refused`() {
        val many = (0..AppTestScript.MAX_STEPS).joinToString(",") { """{"wait":0}""" }
        val result = AppTestScript.parse("""{"steps":[$many]}""", pkg)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("limit is ${AppTestScript.MAX_STEPS}"))
    }

    @Test
    fun `a scenario at the limit is accepted`() {
        val many = (0 until AppTestScript.MAX_STEPS).joinToString(",") { """{"wait":0}""" }
        assertEquals(AppTestScript.MAX_STEPS, AppTestScript.parse("""{"steps":[$many]}""", pkg).getOrThrow().steps.size)
    }

    @Test
    fun `an oversized script is refused before it is parsed`() {
        val huge = "x".repeat(AppTestScript.MAX_SCRIPT_CHARS)
        val result = AppTestScript.parse("""{"steps":[{"wait":0}],"pad":"$huge"}""", pkg)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("larger than"))
    }

    // --- finding an element ------------------------------------------------------

    private fun snapshot(xml: String) = UiSnapshot.parse(xml)

    private fun node(cls: String, text: String = "", id: String = "", desc: String = "",
                     bounds: String = "[0,0][200,80]", enabled: String = "true"): String =
        """<node text="$text" resource-id="$id" class="$cls" package="com.example" content-desc="$desc" enabled="$enabled" clickable="true" bounds="$bounds" />"""

    private fun tree(vararg nodes: String) = "<hierarchy>" + nodes.joinToString("") + "</hierarchy>"

    @Test
    fun `an element is found by its own id, text and label`() {
        val snap = snapshot(tree(
            node("android.widget.Button", text = "Save note", id = "com.example:id/save", desc = "Save the note"),
            node("android.widget.EditText", id = "com.example:id/email", desc = "Email"),
        ))
        assertTrue(AppTestScript.find(snap, AppTestScript.Target(AppTestScript.Selector.ID, "save")).isSuccess)
        assertTrue(AppTestScript.find(snap, AppTestScript.Target(AppTestScript.Selector.TEXT, "save note")).isSuccess)
        assertTrue(AppTestScript.find(snap, AppTestScript.Target(AppTestScript.Selector.LABEL, "save the note")).isSuccess)
    }

    @Test
    fun `a missing element fails with what is on screen`() {
        val snap = snapshot(tree(node("android.widget.Button", text = "Cancel")))
        val result = AppTestScript.find(snap, AppTestScript.Target(AppTestScript.Selector.TEXT, "Save"))
        assertTrue(result.isFailure)
        val message = result.exceptionOrNull()!!.message!!
        assertTrue(message.contains("No element matches"))
        assertTrue("the message must list what is there", message.contains("Cancel"))
    }

    @Test
    fun `two matches are refused rather than guessed`() {
        val snap = snapshot(tree(
            node("android.widget.Button", text = "Save", bounds = "[0,0][100,50]"),
            node("android.widget.Button", text = "Save", bounds = "[0,100][100,150]"),
        ))
        val result = AppTestScript.find(snap, AppTestScript.Target(AppTestScript.Selector.TEXT, "Save"))
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("matches 2 elements"))
    }

    @Test
    fun `an element with no area is not tapped`() {
        val snap = snapshot(tree(node("android.widget.Button", text = "Hidden", bounds = "[10,10][10,10]")))
        assertTrue(AppTestScript.find(snap, AppTestScript.Target(AppTestScript.Selector.TEXT, "Hidden")).isFailure)
    }

    @Test
    fun `an unusable dump is reported, not searched`() {
        val result = AppTestScript.find(
            UiSnapshot.parse(""), AppTestScript.Target(AppTestScript.Selector.TEXT, "Save"),
        )
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("empty"))
    }

    @Test
    fun `the describe helper names what is visible`() {
        val snap = snapshot(tree(node("android.widget.Button", text = "Continue"), node("android.widget.TextView", text = "Welcome")))
        val described = AppTestScript.describe(snap)
        assertTrue(described.contains("Continue"))
        assertTrue(described.contains("Welcome"))
    }
}
