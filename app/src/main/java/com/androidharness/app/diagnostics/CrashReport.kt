package com.androidharness.app.diagnostics

/**
 * Builds the text that is written to a crash file, with every credential removed.
 *
 * ACRA hands over the report as JSON, and the fields that make it useful are also the fields
 * that can leak: `LOGCAT` is a raw tail of the system log, where a pasted key, an
 * `Authorization` header or a build script's `TOKEN=` line ends up verbatim. The redactor is
 * the same one that guards tool output and the diagnostics export, so there is exactly one
 * list of secret shapes to keep current.
 *
 * Two passes, because the redactor matches on a single line:
 *  1. the JSON document as a whole, which also covers a key split across an escaped newline;
 *  2. the document with its `\\n` and `\\r` escapes turned into real line breaks, which is what
 *     the line-oriented rules (assignment, userinfo in a URL) need.
 *
 * The second pass is what is stored. The escapes are optional in JSON string syntax, so the
 * file is still a JSON document whether or not it carried any, and a reader that parses it
 * sees the same fields as before with the secret values replaced.
 */
internal fun redactCrashReport(json: String): String =
    com.androidharness.app.tools.SecretRedactor.redact(
        com.androidharness.app.tools.SecretRedactor.redact(json)
            .replace("\\r\\n", "\n")
            .replace("\\n", "\n")
            .replace("\\r", "\n")
            .replace("\\t", "\t"),
    )
