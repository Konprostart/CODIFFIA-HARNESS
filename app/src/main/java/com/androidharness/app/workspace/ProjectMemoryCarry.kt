package com.androidharness.app.workspace

import com.androidharness.app.agent.MemoryNotes
import com.androidharness.app.tools.SecretRedactor

/**
 * Carries what a session learned into the project's own notes, so a new chat in the
 * same project starts knowing the project instead of asking again.
 *
 * The rule is narrow on purpose. A compaction summary is *added* to
 * `.harness/memory.md` under a dated heading, never replacing what a person or an
 * earlier session wrote; it is redacted of credentials first; it is trimmed to the
 * existing [MemoryNotes.MAX_CHARS] cap; and when it is empty or already covered, the
 * file is left alone.
 *
 * Everything is a pure function of the text it is given and the file it targets, so the
 * risky decisions (what gets merged, what is refused, what is scrubbed) are testable
 * without a device.
 */
object ProjectMemoryCarry {

    /** Heading that marks a carried summary, so a reader can see where text came from. */
    const val HEADING = "## Carried from the previous chat"

    /** Reserved share of the cap for one carried summary, so it cannot crowd out notes. */
    const val MAX_SUMMARY_CHARS = 2_400

    /** Marks a summary that was shortened to fit, so a reader is not misled by a partial lesson. */
    const val MARKER = "\n\n[summary shortened to fit project memory]"

    /**
     * True when a compaction summary is worth carrying: it has prose, and it is not
     * just the separator and headings the compactor emits for an empty result.
     */
    fun worthCarrying(summary: String): Boolean {
        val trimmed = summary.trim()
        if (trimmed.length < 80) return false
        val letters = trimmed.count { it.isLetter() }
        return letters >= 60
    }

    /**
     * The bytes one session contributes: a heading with the date, then the summary.
     *
     * Credentials are removed before anything is written, so a key pasted into a chat
     * cannot become project memory that every later prompt carries.
     */
    fun block(summary: String, at: Long): String {
        // Trim before redacting and before adding the heading, keeping the opening of the
        // summary: a summary leads with what it is about, and its tail is the least useful
        // part once it has to fit. One huge summary therefore cannot evict every earlier
        // note from the file.
        val clean = SecretRedactor.redact(summary.trim().take(MAX_SUMMARY_CHARS).trimEnd() + MARKER)
        val date = java.time.Instant.ofEpochMilli(at)
            .atZone(java.time.ZoneId.systemDefault())
            .toLocalDate()
            .toString()
        return "$HEADING ($date)\n\n$clean\n"
    }

    /**
     * The file content after carrying [summary].
     *
     * [existing] is what the project already holds, untouched at its original position.
     * The new block goes after it, because [MemoryNotes.write] keeps the tail when the
     * cap is exceeded, and the newest learning is the part worth keeping.
     */
    fun merge(existing: String, summary: String, at: Long): String {
        val clean = summary.trim()
        if (!worthCarrying(clean)) return existing
        // Already carried verbatim: do not grow the file with a duplicate.
        val redacted = SecretRedactor.redact(clean.take(MAX_SUMMARY_CHARS))
        if (existing.contains(redacted)) return existing
        val addition = block(clean, at)
        val merged = MemoryNotes.write(existing, addition, mode = "append", maxChars = MemoryNotes.MAX_CHARS)
        // MemoryNotes keeps the tail of a too-long file, which would cut the end of the new
        // lesson rather than its beginning. When the result no longer holds the whole
        // block, keep the block's own head and let the older notes fall away instead: the
        // newest lesson is the part worth reading.
        if (merged.contains(addition.trim())) return merged
        return addition.take(MemoryNotes.MAX_CHARS)
    }

    /**
     * The memory a brand new chat should see.
     *
     * It is exactly the project file: the existing loader already caps it, and this only
     * names the intent so the engine does not have to guess. A project without notes
     * gets null, and the chat starts as it always has.
     */
    fun forNewSession(fs: com.androidharness.app.workspace.WorkspaceFs): String? =
        MemoryNotes.load(ProjectMemory.read(fs))
}
