package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The UI dump reader.
 *
 * The fixtures below are real `uiautomator dump` shapes: a Compose screen, a classic
 * Activity with a custom view, an empty tree, a broken document and a screen the app
 * refused to describe. The point of every case is that the reader never invents a node.
 */
class UiSnapshotTest {

    private val composeScreen = """
        <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
        <hierarchy rotation="0">
          <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.example.app"
                content-desc="" checkable="false" checked="false" clickable="false" enabled="true"
                focusable="false" focused="false" scrollable="false" long-clickable="false" password="false"
                selected="false" bounds="[0,0][1080,2400]">
            <node index="0" text="" resource-id="" class="android.widget.LinearLayout" package="com.example.app"
                  content-desc="" clickable="false" enabled="true" focused="false" selected="false"
                  bounds="[0,80][1080,2400]">
              <node index="0" text="Sign up" resource-id="com.example.app:id/title" class="android.widget.TextView"
                    package="com.example.app" content-desc="" clickable="false" enabled="true" focused="false"
                    selected="false" bounds="[48,120][600,180]" />
              <node index="1" text="" resource-id="com.example.app:id/email" class="android.widget.EditText"
                    package="com.example.app" content-desc="Email" clickable="true" enabled="true"
                    focused="true" selected="false" bounds="[48,220][1032,300]" />
              <node index="2" text="Create account" resource-id="com.example.app:id/submit" class="android.widget.Button"
                    package="com.example.app" content-desc="" clickable="true" enabled="false" focused="false"
                    selected="false" bounds="[48,340][1032,440]" />
              <node index="3" text="" resource-id="" class="android.widget.CheckBox" package="com.example.app"
                    content-desc="Accept the terms" clickable="true" enabled="true" focused="false" selected="false"
                    checked="true" bounds="[48,470][96,518]" />
            </node>
          </node>
        </hierarchy>
    """.trimIndent()

    // --- parsing ---------------------------------------------------------------

    @Test
    fun `a compose screen becomes a short list with positions`() {
        val snapshot = UiSnapshot.parse(composeScreen)
        assertNull(snapshot.problem)
        assertEquals("com.example.app", snapshot.packageName)
        assertEquals(4, snapshot.nodes.size)

        val title = snapshot.nodes[0]
        assertEquals("TextView", title.type)
        assertEquals("Sign up", title.text)
        assertEquals(48, title.left)
        assertEquals(120, title.top)
        assertEquals(552, title.width)
        assertEquals(60, title.height)
        assertFalse(title.looksTappable)
    }

    @Test
    fun `an edit text keeps its label and its focused state`() {
        val email = UiSnapshot.parse(composeScreen).nodes[1]
        assertEquals("EditText", email.type)
        assertNull(email.text)
        assertEquals("Email", email.label)
        assertEquals("email", email.id)
        assertTrue(email.focused)
        assertTrue(email.clickable)
    }

    @Test
    fun `disabled and checked are read, not guessed`() {
        val nodes = UiSnapshot.parse(composeScreen).nodes
        val button = nodes.single { it.type == "Button" }
        assertFalse("a disabled button must be reported disabled", button.enabled)

        val checkbox = nodes.single { it.type == "CheckBox" }
        assertEquals(true, checkbox.checked)

        // A TextView has no checked state at all; it must not be reported as unchecked.
        assertNull(nodes.first { it.type == "TextView" }.checked)
    }

    @Test
    fun `the container with nothing of its own is left out but its children are not`() {
        val types = UiSnapshot.parse(composeScreen).nodes.map { it.type }
        // FrameLayout/LinearLayout wrappers carry no text, label or click; they are dropped.
        assertFalse("a bare wrapper is noise", types.contains("FrameLayout"))
        assertFalse(types.contains("LinearLayout"))
        assertEquals(listOf("TextView", "EditText", "Button", "CheckBox"), types)
    }

    @Test
    fun `a zero-area node cannot be tapped and is dropped`() {
        val xml = hierarchy(
            node("android.widget.Button", bounds = "[100,100][100,140]", text = "zero width"),
            node("android.widget.Button", bounds = "[100,100][200,100]", text = "zero height"),
            node("android.widget.Button", bounds = "[100,100][200,140]", text = "real"),
        )
        val nodes = UiSnapshot.parse(xml).nodes
        assertEquals(1, nodes.size)
        assertEquals("real", nodes.single().text)
    }

    // --- failures are stated, not hidden ---------------------------------------

    @Test
    fun `an empty dump says why instead of returning an empty screen`() {
        for (raw in listOf(null, "", "   ")) {
            val snapshot = UiSnapshot.parse(raw)
            assertNotNull(snapshot.problem)
            assertTrue(snapshot.nodes.isEmpty())
        }
    }

    @Test
    fun `a dump that is not xml is reported`() {
        val snapshot = UiSnapshot.parse("ERROR: could not get idle state.")
        assertNotNull(snapshot.problem)
        assertTrue(snapshot.problem!!.contains("did not return XML"))
    }

    @Test
    fun `broken xml is reported rather than half parsed`() {
        val snapshot = UiSnapshot.parse("<hierarchy><node class=\"android.widget.Button\"")
        assertNotNull(snapshot.problem)
        assertTrue(snapshot.nodes.isEmpty())
    }

    @Test
    fun `a tree with no usable elements explains the likely cause`() {
        val snapshot = UiSnapshot.parse(hierarchy(node("android.widget.FrameLayout", bounds = "[0,0][1080,2400]") as String))
        assertNotNull(snapshot.problem)
        assertTrue(snapshot.problem!!.contains("no readable elements"))
    }

    @Test
    fun `a node without bounds or class is skipped, not guessed`() {
        val xml = """
            <hierarchy>
              <node text="no class" bounds="[0,0][100,100]" />
              <node class="android.widget.Button" text="no bounds" />
              <node class="android.widget.Button" text="good" bounds="[0,0][100,50]" />
            </hierarchy>
        """.trimIndent()
        val nodes = UiSnapshot.parse(xml).nodes
        assertEquals(1, nodes.size)
        assertEquals("good", nodes.single().text)
    }

    // --- limits -------------------------------------------------------------------

    @Test
    fun `a very long screen is capped and says it was cut`() {
        val many = (0 until 200).joinToString("\n") {
            node("android.widget.Button", text = "b$it", bounds = "[0,${it * 60}][200,${it * 60 + 50}]")
        }
        val snapshot = UiSnapshot.parse(hierarchy(many), maxNodes = 20)
        assertEquals(20, snapshot.nodes.size)
        assertTrue(snapshot.truncated)
        val text = UiSnapshot.format(snapshot)
        assertTrue(text.contains("only the first 20 are shown"))
    }

    @Test
    fun `the default cap is applied without an explicit limit`() {
        val many = (0 until UiSnapshot.MAX_NODES + 30).joinToString("\n") {
            node("android.widget.Button", text = "b$it", bounds = "[0,0][200,50]")
        }
        assertTrue(UiSnapshot.parse(hierarchy(many)).truncated)
    }

    // --- formatting ---------------------------------------------------------------

    @Test
    fun `a line carries only what is set, plus a tap target`() {
        val button = UiSnapshot.parse(composeScreen).nodes.single { it.type == "Button" }
        val line = UiSnapshot.line(button)
        // Nodes are renumbered from zero in listing order, not by the dump index.
        assertTrue(line.startsWith("[2] Button \"Create account\""))
        assertTrue(line.contains("id=submit"))
        assertTrue(line.contains("at=48,340"))
        // [48,340][1032,440]: 1032-48 = 984 wide, 100 tall.
        assertTrue(line.contains("984x100"))
        assertTrue("the centre must be printed for a tap", line.contains("centre="))
        assertTrue(line.contains("disabled"))
    }

    @Test
    fun `an unchecked box does not spend a token on the default`() {
        val xml = hierarchy(node("android.widget.CheckBox", text = "News", checked = "false", bounds = "[0,0][40,40]"))
        assertFalse(UiSnapshot.line(UiSnapshot.parse(xml).nodes.single()).contains("checked"))
    }

    @Test
    fun `long text is clipped so one row cannot flood the context`() {
        val long = "x".repeat(300)
        val xml = hierarchy(node("android.widget.TextView", text = long, bounds = "[0,0][100,40]"))
        val line = UiSnapshot.line(UiSnapshot.parse(xml).nodes.single())
        assertTrue("a 300 character label must be shortened", line.length < 200)
    }

    @Test
    fun `a quote inside a label cannot break the line`() {
        // uiautomator escapes a quote as &quot; because a raw one would break the attribute.
        val xml = hierarchy(node("android.widget.Button", text = "He said &quot;go&quot;", bounds = "[0,0][100,40]"))
        val parsed = UiSnapshot.parse(xml)
        assertNull(parsed.problem)
        val line = UiSnapshot.line(parsed.nodes.single())
        assertTrue(line.contains("\\\"go\\\""))
        assertEquals(1, line.lines().size)
    }

    @Test
    fun `the formatted screen names the package and the tap instruction`() {
        val text = UiSnapshot.format(UiSnapshot.parse(composeScreen))
        assertTrue(text.startsWith("Screen of com.example.app"))
        assertTrue(text.contains("4 elements"))
        assertTrue(text.contains("input tap X Y"))
    }

    // --- find ---------------------------------------------------------------------

    @Test
    fun `finding a word reports the element and where it is`() {
        val snapshot = UiSnapshot.parse(composeScreen)
        val answer = UiSnapshot.find(snapshot, "create account")
        assertTrue(answer.contains("1 match"))
        assertTrue(answer.contains("centre="))
    }

    @Test
    fun `finding a word that is not there says so and lists what is`() {
        val answer = UiSnapshot.find(UiSnapshot.parse(composeScreen), "delete account")
        assertTrue(answer.startsWith("No element matches"))
        assertTrue(answer.contains("Sign up"))
    }

    @Test
    fun `finding on an unusable screen reports the problem`() {
        val answer = UiSnapshot.find(UiSnapshot.parse(""), "anything")
        assertTrue(answer.contains("The UI dump was empty"))
    }

    @Test
    fun `find can match by label and by id, not only by text`() {
        val snapshot = UiSnapshot.parse(composeScreen)
        assertTrue(UiSnapshot.find(snapshot, "Email").contains("EditText"))
        assertTrue(UiSnapshot.find(snapshot, "submit").contains("Button"))
    }

    // --- helpers ------------------------------------------------------------------

    private fun hierarchy(vararg nodes: String): String =
        "<?xml version='1.0' encoding='UTF-8'?><hierarchy>" + nodes.joinToString("") + "</hierarchy>"

    private fun node(
        cls: String,
        text: String = "",
        bounds: String = "[0,0][10,10]",
        checked: String = "",
        desc: String = "",
        clickable: String = "false",
    ): String = buildString {
        append("<node index=\"0\" text=\"").append(text)
        append("\" resource-id=\"\" class=\"").append(cls)
        append("\" package=\"com.example\" content-desc=\"").append(desc)
        append("\" checked=\"").append(checked).append("\"")
        append(" clickable=\"").append(clickable)
        append("\" enabled=\"true\" focused=\"false\" selected=\"false\" bounds=\"").append(bounds)
        append("\" />")
    }
}
