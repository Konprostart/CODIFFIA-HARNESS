package com.androidharness.app.core

/**
 * The starting task a new project hands its first chat.
 *
 * A project is created with a name, a description and workspaces; the name is a label, while
 * the description is the only thing that says what the work is. Without a prompt the first
 * chat opens empty and the person repeats themselves, so the description becomes the first
 * message, once.
 *
 * Rules that keep this from becoming noise:
 *  - no description (or whitespace only) means no prompt at all, never an empty message;
 *  - the text is wrapped, so the agent knows the project it is in, and the description is
 *    also kept on the project row, so a later chat can read it rather than guess;
 *  - the prompt is not repeated: [forProject] is called once, when the project is created.
 */
object ProjectBrief {

    /** A description longer than this is a document; the field is a summary. */
    const val MAX_DESCRIPTION_CHARS = 2_000

    /**
     * What is stored as the project's description, or null when the person left it blank.
     *
     * Whitespace-only input and the editor's placeholder both mean "not given".
     */
    fun normalize(description: String?): String? =
        description?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_DESCRIPTION_CHARS)

    /**
     * The first message for a new project's chat, or null when there is nothing to say.
     *
     * [projectName] is a label, so it is used only to set the scene. An existing project
     * opened later passes [firstChat] = false and gets null: re-sending the brief on every
     * chat would bury the real question under a repeated preamble.
     */
    fun forProject(projectName: String?, description: String?, firstChat: Boolean = true): String? {
        if (!firstChat) return null
        val brief = normalize(description) ?: return null
        val name = normalize(projectName)
        return buildString {
            append("Starting work in this project")
            if (name != null) append(" - ").append(name)
            append(".\n\n")
            append("What this project is for:\n")
            append(brief)
            append("\n\n")
            append("Begin with the work described above. Ask before doing anything destructive, ")
            append("and check the project files first so your plan fits what is already here.")
        }
    }
}
