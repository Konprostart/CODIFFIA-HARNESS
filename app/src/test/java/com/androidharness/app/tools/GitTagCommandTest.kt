package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Command-shape and validation guarantees for `git_tag`, exercised against a real
 * temporary repository so the ref rules are proven by git rather than by string
 * comparison. The tool class is not instantiated here: its constructor needs the
 * shell router, so the tests drive the same `gitCmd` shapes the tool builds and the
 * name guard that runs before any command.
 */
class GitTagCommandTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun shell(command: String): Pair<Int, String> {
        val process = ProcessBuilder("/system/bin/sh", "-c", command)
            .directory(tmp.root)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        return process.waitFor() to output
    }

    private fun success(command: String): String {
        val (code, output) = shell(command)
        check(code == 0) { "Command failed ($code): $command\n$output" }
        return output
    }

    private fun repo() {
        success(gitCmd("init", "config user.name Test", "config user.email test@example.com"))
        tmp.root.resolve("f.txt").writeText("first")
        success(gitCmd("add -A", "commit -m initial"))
    }

    /** Same rule the tool applies before building a command. */
    private fun validName(name: String) = Regex("[A-Za-z0-9._/-]{1,200}").matches(name) &&
        !name.endsWith("/") && !name.contains("..") && !name.startsWith("-")

    @Test
    fun `list reports no tags then the created ones`() {
        repo()
        val (_, empty) = shell(gitCmd("tag --sort=-creatordate --format='%(refname:strip=2)\\t%(objecttype)\\t%(subject)'"))
        assertEquals("", empty.trim())
        success(gitCmd("tag 'v1'"))
        success(gitCmd("tag -a 'v2' -m 'release two' HEAD"))
        val listed = success(gitCmd("tag --sort=-creatordate --format='%(refname:strip=2)\\t%(objecttype)\\t%(subject)'"))
        assertTrue(listed, listed.contains("v1"))
        assertTrue(listed, listed.contains("v2"))
        // The annotated tag is distinguishable from the lightweight one.
        assertTrue(listed.lines().first { it.startsWith("v2") }.contains("tag"))
        assertTrue(listed.lines().first { it.startsWith("v1") }.contains("commit"))
    }

    @Test
    fun `create tags HEAD and an annotated tag keeps its message`() {
        repo()
        success(gitCmd("tag 'light'"))
        assertEquals("commit", success("git cat-file -t refs/tags/light").trim())
        success(gitCmd("tag -a 'annotated' -m 'my message' HEAD"))
        assertEquals("tag", success("git cat-file -t refs/tags/annotated").trim())
        assertTrue(success("git tag -l --format='%(contents:subject)' annotated").contains("my message"))
    }

    @Test
    fun `an existing tag is refused unless forced`() {
        repo()
        success(gitCmd("tag 'v1'"))
        // The guard the tool prepends: rev-parse succeeds only when the ref exists.
        val guard = "git rev-parse -q --verify 'refs/tags/v1' >/dev/null 2>&1 && { echo exists; exit 1; }; "
        val (code, out) = shell(guard + gitCmd("tag 'v1'"))
        assertEquals(1, code)
        assertTrue(out.contains("exists"))

        // force=true moves it: the same name now points at a newer commit.
        tmp.root.resolve("g.txt").writeText("second")
        success(gitCmd("add -A", "commit -m second"))
        val before = success("git rev-parse 'v1^{commit}'").trim()
        success(gitCmd("tag -f 'v1' HEAD"))
        val after = success("git rev-parse 'v1^{commit}'").trim()
        assertTrue("forced tag should move", before != after)
    }

    @Test
    fun `delete removes the local tag only`() {
        repo()
        success(gitCmd("tag 'doomed'"))
        success(gitCmd("tag -d 'doomed'"))
        val (code, _) = shell("git rev-parse -q --verify 'refs/tags/doomed' >/dev/null 2>&1")
        assertTrue("tag should be gone", code != 0)
    }

    @Test
    fun `invalid tag names are refused before any command runs`() {
        for (bad in listOf("", " ", "has space", "../escape", "-rf", "trailing/", "double..dot")) {
            assertFalse("'$bad' must be rejected", validName(bad))
        }
        for (good in listOf("v1", "v1.0.0", "release/2026-12", "a_b-c.1")) {
            assertTrue("'$good' must be accepted", validName(good))
        }
    }

    @Test
    fun `push sends the tag to a remote and never deletes it there`() {
        repo()
        success(gitCmd("tag 'v1'"))
        val remote = tmp.root.resolve("remote.git").absolutePath
        success("git init -q --bare '$remote'")
        success(gitCmd("remote add origin '$remote'"))
        success(gitCmd("push 'origin' 'refs/tags/v1'"))
        val (_, listed) = shell("git --git-dir='$remote' tag -l")
        assertTrue(listed.trim() == "v1")

        // A second push of the same ref is a no-op, not a delete.
        success(gitCmd("push 'origin' 'refs/tags/v1'"))
        val (_, stillThere) = shell("git --git-dir='$remote' tag -l")
        assertEquals("v1", stillThere.trim())
    }
}
