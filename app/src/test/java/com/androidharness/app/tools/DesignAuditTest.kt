package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The design audit.
 *
 * Every case here exists because a static checker is easy to make noisy: the point is
 * that a `CERTAIN` finding really is proved by the line it points at, and that a
 * preference never gets dressed up as a defect. Both a clean layout and a clean Compose
 * screen must come back empty.
 */
class DesignAuditTest {

    private fun layout(text: String, path: String = "app/src/main/res/layout/activity_main.xml") =
        DesignAudit.audit(mapOf(path to text))

    // --- certain problems -------------------------------------------------------

    @Test
    fun `a literal colour in a layout is a certain problem`() {
        val report = layout("""<TextView android:layout_width="wrap_content" android:textColor="#FF112233" />""")
        val finding = report.certain.single()
        assertEquals(DesignAudit.Kind.HARDCODED_COLOR, finding.kind)
        assertEquals("#FF112233", finding.measured)
        assertEquals(1, finding.line)
    }

    @Test
    fun `a colour defined in a theme file is not a problem`() {
        val report = DesignAudit.audit(
            mapOf("app/src/main/res/values/colors.xml" to """<resources><color name="brand">#FF112233</color></resources>"""),
        )
        assertTrue("a colour definition is the definition, not a hardcoded use", report.isEmpty)
    }

    @Test
    fun `text below the readable floor is certain, and dp text is certain too`() {
        val small = layout("""<TextView android:textSize="9sp" />""")
        assertEquals(DesignAudit.Kind.SMALL_TEXT, small.certain.single().kind)
        assertEquals("9sp", small.certain.single().measured)

        val dp = layout("""<TextView android:textSize="14dp" />""")
        assertEquals(DesignAudit.Kind.FIXED_DP_TEXT_SIZE, dp.certain.single().kind)
    }

    @Test
    fun `body text at the floor is accepted`() {
        assertTrue(layout("""<TextView android:textSize="14sp" />""").isEmpty)
        assertTrue(layout("""<TextView android:textSize="11sp" />""").isEmpty)
    }

    @Test
    fun `an image with no description is certain, and one with a description is fine`() {
        val missing = layout("""<ImageView android:layout_width="24dp" android:layout_height="24dp" />""")
        assertEquals(DesignAudit.Kind.MISSING_CONTENT_DESCRIPTION, missing.certain.single().kind)

        val labelled = layout(
            """<ImageView android:layout_width="24dp" android:layout_height="24dp" android:contentDescription="@string/add" />""",
        )
        assertTrue(labelled.isEmpty)

        // A multi-line tag is still checked: the description may be two lines down.
        val multiline = layout(
            """
            <ImageView
                android:layout_width="24dp"
                android:contentDescription="Add note"
                android:layout_height="24dp" />
            """.trimIndent(),
        )
        assertTrue(multiline.isEmpty)
    }

    @Test
    fun `a decorative image marked null is accepted`() {
        val report = layout("""<ImageView android:contentDescription="@null" />""")
        assertTrue(report.isEmpty)
    }

    // --- review, not defect ------------------------------------------------------

    @Test
    fun `spacing off the scale is a review item, never certain`() {
        val report = layout("""<View android:layout_marginTop="18dp" />""")
        assertTrue(report.certain.isEmpty())
        assertEquals(DesignAudit.Kind.OFF_SCALE_SPACING, report.review.single().kind)
        assertEquals("18dp", report.review.single().measured)
    }

    @Test
    fun `values on the scale and odd values are left alone`() {
        // 16dp is on the scale; 1dp is a hairline; 3dp is rarely a real spacing mistake.
        assertTrue(layout("""<View android:layout_marginTop="16dp" />""").isEmpty)
        assertTrue(layout("""<View android:layout_marginTop="1dp" />""").isEmpty)
    }

    @Test
    fun `a literal string in a layout is a review item`() {
        val report = layout("""<TextView android:text="Hello there" />""")
        assertEquals(DesignAudit.Kind.INLINE_STRING, report.review.single().kind)
        assertTrue(layout("""<TextView android:text="@string/hello" />""").isEmpty)
    }

    // --- Compose -----------------------------------------------------------------

    @Test
    fun `a literal colour inside a screen is certain, and theme colours are not`() {
        val hard = DesignAudit.audit(mapOf("app/src/main/java/com/x/ui/Screen.kt" to """
            Text("Hi", color = Color(0xFF112233))
        """.trimIndent()))
        assertEquals(DesignAudit.Kind.HARDCODED_COLOR, hard.certain.single().kind)

        val themed = DesignAudit.audit(mapOf("app/src/main/java/com/x/ui/Screen.kt" to """
            Text("Hi", color = MaterialTheme.colorScheme.onSurface)
        """.trimIndent()))
        assertTrue(themed.isEmpty)
    }

    @Test
    fun `a palette file may hold literal colours`() {
        val report = DesignAudit.audit(
            mapOf("app/src/main/java/com/x/ui/theme/Color.kt" to "val Brand = Color(0xFF112233)"),
        )
        assertTrue("the theme owns the colours", report.isEmpty)
    }

    @Test
    fun `small Compose font sizes are certain`() {
        val report = DesignAudit.audit(mapOf("app/src/main/java/com/x/Screen.kt" to """Text("x", fontSize = 9.sp)"""))
        assertEquals(DesignAudit.Kind.SMALL_TEXT, report.certain.single().kind)
        assertEquals("9.sp", report.certain.single().measured)
    }

    @Test
    fun `a large Compose font size and a theme one are fine`() {
        assertTrue(DesignAudit.audit(mapOf("a.kt" to """Text("x", fontSize = 16.sp)""")).isEmpty)
        assertTrue(DesignAudit.audit(mapOf("a.kt" to """Text("x", style = MaterialTheme.typography.bodyMedium)""")).isEmpty)
    }

    @Test
    fun `a Compose spacing off the scale is a review item`() {
        val report = DesignAudit.audit(mapOf("a.kt" to """Modifier.padding(14.dp)"""))
        assertTrue(report.certain.isEmpty())
        assertEquals(DesignAudit.Kind.OFF_SCALE_SPACING, report.review.single().kind)
        assertTrue(DesignAudit.audit(mapOf("a.kt" to """Modifier.padding(16.dp)""")).isEmpty)
    }

    // --- scope -------------------------------------------------------------------

    @Test
    fun `only layout xml and kotlin are read`() {
        val report = DesignAudit.audit(
            mapOf(
                "app/src/main/java/com/x/Screen.kt" to "Text(\"x\", color = Color(0xFF000000))",
                "app/src/main/res/values/strings.xml" to "<!-- colors in a values file are not UI code -->",
                "app/src/main/res/drawable/icon.xml" to """<shape><solid android:color="#FF000000"/></shape>""",
                "README.md" to "# Nothing to audit",
            ),
        )
        assertEquals("a drawable and a values file are not a screen", 1, report.findings.size)
        assertTrue(report.certain.single().file.endsWith("Screen.kt"))
    }

    @Test
    fun `an empty project audited clean says so without inventing findings`() {
        assertTrue(DesignAudit.audit(emptyMap()).isEmpty)
        val text = DesignAudit.format(DesignAudit.audit(emptyMap()))
        assertTrue(text.contains("nothing provable was found"))
        assertTrue("a clean report must not imply the screen looks good", text.contains("open it and look"))
    }

    // --- report ------------------------------------------------------------------

    @Test
    fun `findings are ordered by certainty and the report counts each section`() {
        val report = layout(
            """
            <TextView android:textSize="9sp" android:layout_marginTop="18dp" />
            <TextView android:text="Literal" />
            """.trimIndent(),
        )
        val text = DesignAudit.format(report)
        assertTrue(text.contains("Certain problems (1)"))
        assertTrue(text.contains("Worth reviewing (2)"))
        assertTrue(text.contains("Certain 1 - review 2"))
        // Certain comes before review in the body.
        assertTrue(text.indexOf("Certain problems") < text.indexOf("Worth reviewing"))
    }

    @Test
    fun `each finding points at its file and line`() {
        val report = layout(
            """
            <LinearLayout>
            <TextView android:textSize="9sp" />
            </LinearLayout>
            """.trimIndent(),
        )
        val finding = report.certain.single()
        assertEquals(2, finding.line)
        assertTrue(DesignAudit.format(report).contains("activity_main.xml:2"))
    }

    @Test
    fun `a comment line is not audited`() {
        assertTrue(layout("""<!-- <TextView android:textColor="#FF112233" /> -->""").isEmpty)
        assertTrue(
            DesignAudit.audit(mapOf("a.kt" to "// Color(0xFF112233) in a comment")).isEmpty,
        )
    }

    @Test
    fun `a clean layout of a real screen produces nothing`() {
        val clean = """
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent"
                android:layout_height="match_parent"
                android:padding="16dp"
                android:orientation="vertical">
                <TextView
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:layout_marginBottom="8dp"
                    android:text="@string/title"
                    android:textSize="20sp"
                    android:textColor="?attr/colorOnSurface" />
                <ImageView
                    android:layout_width="24dp"
                    android:layout_height="24dp"
                    android:contentDescription="@string/add_note"
                    android:src="@drawable/ic_add" />
                <Button
                    android:layout_width="match_parent"
                    android:layout_height="48dp"
                    android:layout_marginTop="24dp"
                    android:text="@string/save" />
            </LinearLayout>
        """.trimIndent()
        assertTrue(DesignAudit.format(layout(clean)).contains("nothing provable was found"))
    }
}
