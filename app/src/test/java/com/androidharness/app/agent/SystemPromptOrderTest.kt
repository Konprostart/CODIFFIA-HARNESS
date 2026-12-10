package com.androidharness.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The order a system prompt is assembled in.
 *
 * Providers that cache by prefix reuse only the tokens identical from the start of the
 * prompt, so the parts that change between requests must not sit in front of the parts that
 * do not. These cases pin the order and prove that nothing is dropped or reworded.
 */
class SystemPromptOrderTest {

    private fun compose(base: String, toolIndex: String, live: String, todo: String) =
        AgentEngine.composeSystemPrompt(base, toolIndex, live, todo)

    @Test
    fun `the stable part comes before the live part`() {
        val out = compose(
            base = "BASE",
            toolIndex = "TOOLS",
            live = "DEVICE STATUS",
            todo = "TODO",
        )
        assertEquals("BASE" + "TOOLS" + "DEVICE STATUS" + "TODO", out)
        assertTrue("base first", out.indexOf("BASE") < out.indexOf("TOOLS"))
        assertTrue("tools before live status", out.indexOf("TOOLS") < out.indexOf("DEVICE STATUS"))
        assertTrue("live status before the task list", out.indexOf("DEVICE STATUS") < out.indexOf("TODO"))
    }

    @Test
    fun `nothing is added, removed or reworded`() {
        val base = "You are a coding agent."
        val tools = "\n## Tools available for this request\n- files: read_file\n"
        val live = "\n## Live CODIFFIA HARNESS environment\nDevice: Android 16\n"
        val todo = "\n\nCurrent task list (keep this updated via todo_write):\n- [pending] fix\n"

        val out = compose(base, tools, live, todo)

        // Every character of every block survives, exactly once.
        for (block in listOf(base, tools, live, todo)) {
            assertEquals("block must appear exactly once: $block", 1, out.split(block).size - 1)
        }
        assertEquals("total length is the sum, nothing interleaved", base.length + tools.length + live.length + todo.length, out.length)
    }

    @Test
    fun `a blank part contributes nothing rather than empty lines`() {
        assertEquals("BASE", compose("BASE", "", "", ""))
        assertEquals("BASETOOLS", compose("BASE", "TOOLS", "", ""))
        assertEquals("BASE" + "LIVE", compose("BASE", "", "LIVE", ""))
        // Chat requests pass an empty task list and must not gain a stray separator.
        assertEquals("BASETOOLSLIVE", compose("BASE", "TOOLS", "LIVE", ""))
    }

    @Test
    fun `two requests that differ only in live status share a prefix`() {
        val first = compose("BASE", "TOOLS", "DEVICE: Shizuku ready", "TODO: 1")
        val second = compose("BASE", "TOOLS", "DEVICE: Shizuku paused", "TODO: 2")

        val shared = first.commonPrefixWith(second)
        // The prefix covers everything up to the first differing character, which includes
        // whichever part of the live status happens to agree — always at least base + tools.
        assertTrue("the shared prefix starts with base and tools", shared.startsWith("BASE" + "TOOLS"))
        assertTrue("and it is the larger part of the prompt", shared.length > first.length / 2)
    }

    @Test
    fun `two requests that differ in the task list also share a prefix`() {
        val first = compose("BASE", "TOOLS", "", "TODO: item one")
        val second = compose("BASE", "TOOLS", "", "TODO: item two, longer")
        // No live status here, so the shared prefix is exactly base + tools + the common
        // beginning of the task list, never the part that changed.
        assertEquals("BASE" + "TOOLS" + "TODO: item ", first.commonPrefixWith(second))
    }

    @Test
    fun `the real block order is tool index before the live environment`() {
        // Guards the call site: the tool index is built separately now, not appended to the
        // live environment at the end, which is what used to push it behind changing text.
        val out = compose(
            base = "BASE",
            toolIndex = HarnessEnvironmentPrompt.toolIndex(emptyList()),
            live = "\n## Live CODIFFIA HARNESS environment\nDevice: Android 16\n",
            todo = "",
        )
        assertTrue(out.indexOf("## Tools available") < out.indexOf("## Live CODIFFIA HARNESS environment"))
    }
}
