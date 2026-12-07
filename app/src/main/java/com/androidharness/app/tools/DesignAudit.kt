package com.androidharness.app.tools

/**
 * Reads Android UI source and reports what can be *proved* from it, not what merely looks
 * suspicious.
 *
 * Every finding carries a [Confidence], because the difference matters: a raw colour in a
 * layout is a fact, "this spacing feels off" is an opinion, and a static tool that sells
 * the second as the first teaches people to ignore it. [CERTAIN] means the code says so;
 * [REVIEW] means a person should look; [TASTE] is a design preference and is never counted
 * as a defect.
 */
object DesignAudit {

    enum class Confidence { CERTAIN, REVIEW, TASTE }

    enum class Kind {
        HARDCODED_COLOR, SMALL_TEXT, MISSING_CONTENT_DESCRIPTION, OFF_SCALE_SPACING,
        FIXED_DP_TEXT_SIZE, INLINE_STRING,
    }

    data class Finding(
        val kind: Kind,
        val confidence: Confidence,
        val file: String,
        val line: Int,
        val snippet: String,
        val measured: String? = null,
        val detail: String,
    )

    data class Report(val findings: List<Finding>) {
        fun of(confidence: Confidence) = findings.filter { it.confidence == confidence }
        val certain get() = of(Confidence.CERTAIN)
        val review get() = of(Confidence.REVIEW)
        val taste get() = of(Confidence.TASTE)
        val isEmpty get() = findings.isEmpty()
    }

    /** Text below this many sp is hard to read for many adults at normal zoom. */
    const val MIN_TEXT_SP = 11.0

    /** The spacing scale the design skill documents; values off it are worth a look. */
    val SCALE = setOf(0, 2, 4, 8, 12, 16, 24, 32, 40, 48, 64)

    // Path checks use string operations, not a regex: a path rule containing a slash pair
    // is one character away from ending a block comment, and that risk buys nothing.
    private fun definesColours(path: String): Boolean {
        if (!path.contains("res/values")) return false
        val name = path.substringAfterLast('/')
        return name.startsWith("colors") || name.startsWith("themes") || name.startsWith("styles")
    }

    private fun definesDimensions(path: String): Boolean =
        path.contains("res/values") && path.substringAfterLast('/').startsWith("dimen")

    /**
     * Audits [files], a map from workspace-relative path to text.
     *
     * Only layout XML and Kotlin are read; everything else is ignored, so the result is
     * about UI source and not about the project at large.
     */
    fun audit(files: Map<String, String>): Report {
        val findings = mutableListOf<Finding>()
        for ((path, text) in files) {
            when {
                path.endsWith(".xml") && path.contains("res/layout") -> auditLayout(path, text, findings)
                path.endsWith(".kt") -> auditCompose(path, text, findings)
            }
        }
        return Report(findings.sortedWith(compareBy({ it.confidence.ordinal }, { it.file }, { it.line })))
    }

    // --- XML layouts -----------------------------------------------------------

    private val HEX_COLOUR = Regex("\"#([0-9a-fA-F]{3,8})\"")
    private val TEXT_SIZE = Regex("android:textSize\\s*=\\s*\"([0-9.]+)\\s*(sp|dp|px)\"")
    private val DIMENSION_LITERAL = Regex("android:(layout_)?(margin|padding)\\w*\\s*=\\s*\"([0-9.]+)dp\"")
    private val CONTENT_DESC = Regex("android:contentDescription\\s*=\\s*\"([^\"]*)\"")
    private val TEXT_LITERAL = Regex("android:text\\s*=\\s*\"([^\"@]*[A-Za-z][^\"]*)\"")

    private fun auditLayout(path: String, text: String, into: MutableList<Finding>) {
        val coloursAllowed = definesColours(path)
        val dimensionsAllowed = definesDimensions(path)
        val lines = text.lines()
        for (index in lines.indices) {
            val raw = lines[index]
            val line = index + 1
            val trimmed = raw.trim()
            if (trimmed.startsWith("<!--")) continue

            if (!coloursAllowed) {
                HEX_COLOUR.find(raw)?.let { match ->
                    into += Finding(
                        Kind.HARDCODED_COLOR, Confidence.CERTAIN, path, line, trimmed,
                        measured = "#${match.groupValues[1]}",
                        detail = "A colour literal in a layout ignores the theme, so dark mode cannot follow it. " +
                            "Use a colour resource or a theme attribute.",
                    )
                }
            }

            TEXT_SIZE.find(raw)?.let { match ->
                val value = match.groupValues[1].toDoubleOrNull() ?: return@let
                val unit = match.groupValues[2].lowercase()
                if (unit == "dp") {
                    into += Finding(
                        Kind.FIXED_DP_TEXT_SIZE, Confidence.CERTAIN, path, line, trimmed,
                        measured = "${match.groupValues[1]}dp",
                        detail = "Text measured in dp does not follow the system font size. Use sp.",
                    )
                } else if (value < MIN_TEXT_SP) {
                    into += Finding(
                        Kind.SMALL_TEXT, Confidence.CERTAIN, path, line, trimmed,
                        measured = "${match.groupValues[1]}$unit",
                        detail = "Text below ${MIN_TEXT_SP.toInt()}sp is hard to read at normal zoom. " +
                            "Use at least ${MIN_TEXT_SP.toInt()}sp, and 14-16sp for body text.",
                    )
                }
            }

            if (!dimensionsAllowed) {
                DIMENSION_LITERAL.find(raw)?.let { match ->
                    val value = match.groupValues[3].toDoubleOrNull()?.toInt() ?: return@let
                    if (value !in SCALE && value != 1 && value % 2 == 0) {
                        into += Finding(
                            Kind.OFF_SCALE_SPACING, Confidence.REVIEW, path, line, trimmed,
                            measured = "${value}dp",
                            detail = "Not on the spacing scale (${SCALE.sorted().joinToString("/")}). " +
                                "Fine when measured for a reason; otherwise it breaks the rhythm.",
                        )
                    }
                }
            }

            if (raw.contains("<ImageView")) {
                // The description may sit on a later line of a multi-line tag.
                val window = lines.drop(index).take(6).joinToString("\n")
                val description = CONTENT_DESC.find(window)?.groupValues?.get(1)?.trim()
                if (description.isNullOrEmpty()) {
                    into += Finding(
                        Kind.MISSING_CONTENT_DESCRIPTION, Confidence.CERTAIN, path, line, trimmed,
                        detail = "An ImageView without contentDescription is invisible to a screen reader. " +
                            "Give it a short label, or set it to @null when it is decoration.",
                    )
                }
            }

            TEXT_LITERAL.find(raw)?.let { match ->
                if (!match.groupValues[1].startsWith("@")) {
                    into += Finding(
                        Kind.INLINE_STRING, Confidence.REVIEW, path, line, trimmed,
                        measured = match.groupValues[1].take(40),
                        detail = "A literal string in a layout cannot be translated. Use a string resource.",
                    )
                }
            }
        }
    }

    // --- Compose -----------------------------------------------------------------

    private val COMPOSE_COLOUR = Regex("Color\\(\\s*(0x[0-9A-Fa-f]{6,8}|argb\\()")
    private val COMPOSE_TEXT_SIZE = Regex("fontSize\\s*=\\s*([0-9.]+)\\.sp")
    private val COMPOSE_DP_LITERAL = Regex("\\.(padding|size|height|width)\\(\\s*([0-9]+)\\.dp")

    private fun auditCompose(path: String, text: String, into: MutableList<Finding>) {
        // A palette or theme file is where colours are defined; a literal there is correct.
        val themeFile = path.contains("/theme", ignoreCase = true) || path.contains("Color.kt") || path.contains("Palette")
        for ((index, raw) in text.lineSequence().withIndex()) {
            val line = index + 1
            val trimmed = raw.trim()
            if (trimmed.startsWith("//") || trimmed.startsWith("*")) continue

            if (!themeFile) {
                COMPOSE_COLOUR.find(raw)?.let { match ->
                    into += Finding(
                        Kind.HARDCODED_COLOR, Confidence.CERTAIN, path, line, trimmed,
                        measured = match.value.take(20),
                        detail = "A literal colour inside a screen ignores MaterialTheme.colorScheme, so dark " +
                            "mode cannot follow it. Use a theme role.",
                    )
                }
            }

            COMPOSE_TEXT_SIZE.find(raw)?.let { match ->
                val value = match.groupValues[1].toDoubleOrNull() ?: return@let
                if (value < MIN_TEXT_SP) {
                    into += Finding(
                        Kind.SMALL_TEXT, Confidence.CERTAIN, path, line, trimmed,
                        measured = "${match.groupValues[1]}.sp",
                        detail = "Text below ${MIN_TEXT_SP.toInt()}sp is hard to read. Use MaterialTheme.typography " +
                            "or at least ${MIN_TEXT_SP.toInt()}.sp.",
                    )
                }
            }

            COMPOSE_DP_LITERAL.find(raw)?.let { match ->
                val value = match.groupValues[2].toIntOrNull() ?: return@let
                if (value !in SCALE && value % 2 == 0) {
                    into += Finding(
                        Kind.OFF_SCALE_SPACING, Confidence.REVIEW, path, line, trimmed,
                        measured = "${value}.dp",
                        detail = "Not on the spacing scale; check that it is deliberate.",
                    )
                }
            }
        }
    }

    // --- report --------------------------------------------------------------------

    /** The report a model reads: certain first, then what to look at, then taste, with counts. */
    fun format(report: Report, limit: Int = 60): String {
        if (report.isEmpty) {
            return "Design audit: nothing provable was found in the UI source. " +
                "That is not proof the screen looks good - open it and look."
        }
        val out = StringBuilder("Design audit of the UI source\n")
        fun section(title: String, items: List<Finding>, note: String) {
            if (items.isEmpty()) return
            out.append("\n### ").append(title).append(" (").append(items.size).append(")\n")
            out.append(note).append('\n')
            for (finding in items.take(limit)) {
                out.append("- ").append(finding.file).append(':').append(finding.line)
                finding.measured?.let { out.append(" - ").append(it) }
                out.append(": ").append(finding.detail).append('\n')
                out.append("  ").append(finding.snippet.take(100)).append('\n')
            }
            if (items.size > limit) out.append("- ... and ").append(items.size - limit).append(" more\n")
        }
        section("Certain problems", report.certain, "The file says so; fix these.")
        section("Worth reviewing", report.review, "A person should decide; not automatically wrong.")
        section("Taste", report.taste, "Design preferences, not defects.")
        out.append("\nCertain ").append(report.certain.size)
            .append(" - review ").append(report.review.size)
            .append(" - taste ").append(report.taste.size)
        return out.toString().trimEnd()
    }
}
