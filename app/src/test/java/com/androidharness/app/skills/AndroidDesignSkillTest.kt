package com.androidharness.app.skills

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bundled Android design skill.
 *
 * It is a file in `assets/skills`, so the checks that matter are that the parser accepts
 * it, that its front matter is well formed, and that the guidance a person asked for is
 * actually inside it — not merely that a folder exists.
 */
class AndroidDesignSkillTest {

    private val file = File("src/main/assets/skills/android-ui-design/SKILL.md")

    @Test
    fun `the skill file exists where the app loads skills from`() {
        assertTrue("missing ${file.path}", file.isFile)
    }

    @Test
    fun `it parses as a skill with the design category`() {
        val parsed = SkillParser.parse(file.readText())
        assertEquals("android-ui-design", parsed.name)
        assertEquals("design", parsed.category)
        assertTrue(parsed.description.length in 20..200)
    }

    @Test
    fun `it covers the guidance the agent is meant to follow`() {
        val body = file.readText().lowercase()
        for (topic in listOf(
            "type", "spacing", "colour", "contrast", "contentdescription", "dark", "touch target",
            "empty state", "materialtheme", "contentdescription", "inset",
        )) {
            assertTrue("the skill must mention $topic", body.contains(topic))
        }
    }

    @Test
    fun `it says how to verify a screen after writing it`() {
        val body = file.readText()
        assertTrue("the skill must point at the audit", body.contains("design_audit"))
        assertTrue("the skill must point at the live check", body.contains("snapshot"))
    }

    @Test
    fun `it sticks to the skill contract the loader enforces`() {
        val text = file.readText()
        // Front matter first, then a body: a stray second front-matter block would break parsing.
        assertTrue(text.startsWith("---"))
        assertEquals("exactly two front-matter fences", 2, text.lines().count { it.trim() == "---" })
        assertFalse("no placeholder text left in the skill", text.contains("TODO"))
    }

    @Test
    fun `it does not duplicate the bundled design-tokens skill title`() {
        val tokens = File("src/main/assets/skills/design-tokens/SKILL.md")
        assertTrue(tokens.isFile)
        val designName = SkillParser.parse(file.readText()).name
        val tokenName = SkillParser.parse(tokens.readText()).name
        assertTrue("two skills must not share a name", designName != tokenName)
    }
}
