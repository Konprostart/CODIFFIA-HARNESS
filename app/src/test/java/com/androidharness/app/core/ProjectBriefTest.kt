package com.androidharness.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A new project's description becomes its first message, once, and only when given. */
class ProjectBriefTest {

    @Test
    fun `a blank description is no description`() {
        assertNull(ProjectBrief.normalize(null))
        assertNull(ProjectBrief.normalize(""))
        assertNull(ProjectBrief.normalize("   \n\t "))
        assertNull(ProjectBrief.forProject("Alpha", "   "))
    }

    @Test
    fun `a description is trimmed and bounded`() {
        assertEquals("Build the app", ProjectBrief.normalize("  Build the app \n"))
        val long = "x".repeat(ProjectBrief.MAX_DESCRIPTION_CHARS + 500)
        assertEquals(ProjectBrief.MAX_DESCRIPTION_CHARS, ProjectBrief.normalize(long)!!.length)
    }

    @Test
    fun `the first chat receives the project and the description`() {
        val prompt = ProjectBrief.forProject("Alpha", "Fix the login screen")!!
        assertTrue(prompt.contains("Alpha"))
        assertTrue(prompt.contains("Fix the login screen"))
    }

    @Test
    fun `a nameless project still gets the description`() {
        val prompt = ProjectBrief.forProject(null, "Fix the login screen")!!
        assertTrue(prompt.contains("Fix the login screen"))
        // No name means no quoted scene-setting: the prompt must not open a pair of quotes.
        assertTrue("unexpected quoted name in: $prompt", !prompt.contains("\""))
    }

    @Test
    fun `opening an existing project sends nothing again`() {
        assertNull(ProjectBrief.forProject("Alpha", "Fix the login screen", firstChat = false))
    }

    @Test
    fun `the description appears exactly once so the prompt is not doubled`() {
        val prompt = ProjectBrief.forProject("Alpha", "Fix the login screen")!!
        assertEquals(1, Regex("Fix the login screen").findAll(prompt).count())
    }
}
