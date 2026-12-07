package com.androidharness.app.tools

/**
 * A repeatable test scenario for one Android application.
 *
 * A scenario is data, not code: it can be re-run verbatim after a fix, which is what makes
 * "did my change break anything" answerable. The format is deliberately small — five step
 * kinds, three ways to name an element — because every extra option is another way for a
 * test to be wrong.
 *
 * Parsing is strict. An unknown step, a bad type, a missing field or a value outside the
 * documented range is refused with the reason, rather than being skipped: a silently
 * ignored step is worse than a failed one.
 */
object AppTestScript {

    /** How an element is named. A resource id is the most precise, a label the least. */
    enum class Selector { ID, TEXT, LABEL }

    data class Target(val by: Selector, val value: String) {
        /** The words a person reads in a failure message. */
        override fun toString(): String = when (by) {
            Selector.ID -> "id \"$value\""
            Selector.TEXT -> "text \"$value\""
            Selector.LABEL -> "label \"$value\""
        }
    }

    sealed class Step {
        abstract val label: String
        data class Tap(val target: Target) : Step() { override val label = "tap ${target}" }
        data class Type(val field: Target, val text: String) : Step() { override val label = "type into ${field}" }
        data class Expect(val target: Target) : Step() { override val label = "expect ${target}" }
        data class Wait(val ms: Int) : Step() { override val label = "wait ${ms}ms" }
        data object NoCrash : Step() { override val label = "check no-crash" }
    }

    /**
     * A validated scenario. [appPackage] comes from the project, never from the script:
     * a test file cannot aim the runner at someone else's app.
     */
    data class Scenario(val name: String, val appPackage: String, val steps: List<Step>)

    /** A scenario that did not pass validation, with every reason found. */
    data class Problem(val message: String)

    // --- limits --------------------------------------------------------------------

    /** A scenario longer than this is a test suite, not a smoke test. */
    const val MAX_STEPS = 60
    /** Where a step waits, it waits this long or less. */
    const val MAX_WAIT_MS = 5_000
    /** A typed string is a test value, not a document. */
    const val MAX_TEXT_CHARS = 200
    /** The whole file, so a runaway generator cannot exhaust the parser. */
    const val MAX_SCRIPT_CHARS = 16_000

    /** Steps that change the screen; used to decide whether a no-crash check is meaningful. */
    val MUTATING: Set<Class<*>> = setOf(Step.Tap::class.java, Step.Type::class.java)

    /**
     * Reads [json] for [appPackage], the package resolved from the active project.
     *
     * Returns the scenario or the reason it was refused. Validation collects the first
     * problem, because a script is fixed from the top down and one clear message beats
     * five cascading ones.
     */
    fun parse(json: String?, appPackage: String): Result<Scenario> {
        if (json.isNullOrBlank()) return Result.failure(IllegalArgumentException("The test scenario is empty."))
        if (json.length > MAX_SCRIPT_CHARS) {
            return Result.failure(IllegalArgumentException("The scenario is larger than $MAX_SCRIPT_CHARS characters."))
        }
        if (!appPackage.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))) {
            return Result.failure(IllegalArgumentException("The project has no usable application id: '$appPackage'."))
        }
        val root = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(json) }.getOrNull()
            as? kotlinx.serialization.json.JsonObject
            ?: return Result.failure(IllegalArgumentException("The scenario is not a JSON object."))

        val name = root.string("name")?.takeIf { it.isNotBlank() } ?: "Untitled test"
        val stepsArray = root["steps"] as? kotlinx.serialization.json.JsonArray
            ?: return Result.failure(IllegalArgumentException("The scenario needs a \"steps\" array."))
        if (stepsArray.isEmpty()) return Result.failure(IllegalArgumentException("The scenario has no steps."))
        if (stepsArray.size > MAX_STEPS) {
            return Result.failure(IllegalArgumentException("The scenario has ${stepsArray.size} steps; the limit is $MAX_STEPS."))
        }

        val steps = mutableListOf<Step>()
        for ((index, element) in stepsArray.withIndex()) {
            val obj = element as? kotlinx.serialization.json.JsonObject
                ?: return Result.failure(IllegalArgumentException("Step ${index + 1} is not an object."))
            val step = step(obj, index)
            step.exceptionOrNull()?.let { return Result.failure(it) }
            steps += step.getOrThrow()
        }
        return Result.success(Scenario(name, appPackage, steps))
    }

    private fun step(obj: kotlinx.serialization.json.JsonObject, index: Int): Result<Step> {
        val where = "Step ${index + 1}"
        // Exactly one kind per step: two kinds in one object is a script that guessed.
        val kinds = listOf("tap", "type", "expect", "wait", "check").filter { it in obj.keys }
        if (kinds.isEmpty()) return Result.failure(IllegalArgumentException("$where has no step kind (tap, type, expect, wait, check)."))
        if (kinds.size > 1) return Result.failure(IllegalArgumentException("$where names more than one step kind: ${kinds.joinToString()}."))

        return when (val kind = kinds.single()) {
            "tap" -> target(obj, "tap", where).map { Step.Tap(it) }
            "expect" -> target(obj, "expect", where).map { Step.Expect(it) }
            "type" -> {
                val field = target(obj, "type", where)
                if (field.isFailure) return field.map { Step.Type(it, "") }
                val text = obj.string("text")
                    ?: return Result.failure(IllegalArgumentException("$where needs a \"text\" to type."))
                if (text.length > MAX_TEXT_CHARS) {
                    return Result.failure(IllegalArgumentException("$where types ${text.length} characters; the limit is $MAX_TEXT_CHARS."))
                }
                Result.success(Step.Type(field.getOrThrow(), text))
            }
            "wait" -> {
                val primitive = obj["wait"] as? kotlinx.serialization.json.JsonPrimitive
                    ?: return Result.failure(IllegalArgumentException("$where needs a number of milliseconds in \"wait\"."))
                // A non-string primitive keeps "0" available; contentOrNull would hide it.
                val raw: String? = if (primitive.isString) primitive.contentOrNull else primitive.content
                val ms = raw?.toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("$where: \"wait\" must be a whole number of milliseconds."))
                if (ms !in 0..MAX_WAIT_MS) {
                    return Result.failure(IllegalArgumentException("$where waits ${ms}ms; allowed is 0..$MAX_WAIT_MS."))
                }
                Result.success(Step.Wait(ms))
            }
            "check" -> {
                val value = obj.string("check") ?: ""
                if (value != "no-crash") {
                    return Result.failure(IllegalArgumentException("$where: the only check is \"no-crash\", not \"$value\"."))
                }
                Result.success(Step.NoCrash)
            }
            else -> Result.failure(IllegalArgumentException("$where uses an unknown step kind \"$kind\"."))
        }
    }

    /**
     * A step's element, named three ways: `"tap": "Save"` is text, `"tap": {"id": "save"}`
     * is an id, `"tap": {"label": "Save note"}` is an accessibility label.
     */
    private fun target(obj: kotlinx.serialization.json.JsonObject, kind: String, where: String): Result<Target> {
        return when (val value = obj[kind]) {
            is kotlinx.serialization.json.JsonPrimitive -> {
                val text = value.contentOrNull ?: ""
                if (text.isBlank()) Result.failure(IllegalArgumentException("$where has an empty $kind."))
                else Result.success(Target(Selector.TEXT, text))
            }
            is kotlinx.serialization.json.JsonObject -> {
                val named = listOf(Selector.ID to "id", Selector.TEXT to "text", Selector.LABEL to "label")
                    .filter { it.second in value.keys }
                if (named.isEmpty()) {
                    Result.failure(IllegalArgumentException("$where needs one of \"id\", \"text\" or \"label\"."))
                } else if (named.size > 1) {
                    Result.failure(IllegalArgumentException("$where names more than one selector: ${named.joinToString { it.second }}."))
                } else {
                    val (selector, key) = named.single()
                    val text = value.string(key) ?: ""
                    if (text.isBlank()) Result.failure(IllegalArgumentException("$where has an empty $key."))
                    else Result.success(Target(selector, text))
                }
            }
            else -> Result.failure(IllegalArgumentException("$where needs a word or an object with id, text or label."))
        }
    }

    private fun kotlinx.serialization.json.JsonObject.string(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

    private val kotlinx.serialization.json.JsonPrimitive.contentOrNull: String?
        get() = (this as? kotlinx.serialization.json.JsonPrimitive)?.let {
            if (it.isString) it.content else null
        }

    // --- matching ------------------------------------------------------------------

    /**
     * The element a target names, or the reason it cannot be used.
     *
     * An id is exact. A text or label match is case-insensitive and may be partial, which is
     * what people expect from "tap Sign up" when the button reads "Sign up now" — but two
     * matches are refused rather than guessed, because a wrong tap makes a test lie.
     */
    fun find(snapshot: UiSnapshot.Snapshot, target: Target): Result<UiSnapshot.Node> {
        if (snapshot.problem != null && snapshot.nodes.isEmpty()) {
            return Result.failure(IllegalStateException(snapshot.problem))
        }
        val matches = when (target.by) {
            Selector.ID -> snapshot.nodes.filter { it.id.equals(target.value, ignoreCase = true) }
            Selector.TEXT -> snapshot.nodes.filter { node -> node.text?.contains(target.value, ignoreCase = true) == true }
            Selector.LABEL -> snapshot.nodes.filter { node -> node.label?.contains(target.value, ignoreCase = true) == true }
        }
        val usable = matches.filter { it.width > 0 && it.height > 0 }
        return when {
            usable.isEmpty() -> Result.failure(
                IllegalStateException("No element matches $target. On screen: ${describe(snapshot)}"),
            )
            usable.size > 1 -> Result.failure(
                IllegalStateException(
                    "$target matches ${usable.size} elements, so no tap was sent: " +
                        usable.take(4).joinToString("; ") { UiSnapshot.line(it) },
                ),
            )
            else -> Result.success(usable.single())
        }
    }

    /** A short list of what is on screen, for a failure message that can be acted on. */
    fun describe(snapshot: UiSnapshot.Snapshot): String {
        if (snapshot.nodes.isEmpty()) return snapshot.problem ?: "(nothing readable)"
        return snapshot.nodes.take(10).joinToString(", ") {
            it.text?.take(24) ?: it.label?.take(24) ?: it.id ?: it.type
        }
    }
}
