package com.androidharness.app.tools

/**
 * Turns a `uiautomator dump` document into a short list an agent can reason about.
 *
 * The dump is Android's own accessibility tree. It is the only screen description the
 * phone gives for free, and it is what a tap has to aim at. Nothing here invents a node:
 * every field printed comes from an attribute in the XML, and a node without enough of
 * them is dropped rather than guessed.
 *
 * The output is deliberately terse — one line per element, short type names, only
 * non-default states — because it goes into a model's context, where a verbose tree costs
 * tokens and hides the part that matters.
 */
object UiSnapshot {

    /** One interactive or textual node from the dump. */
    data class Node(
        val index: Int,
        /** Short type: `Button`, `EditText`, `TextView`, not the fully qualified class. */
        val type: String,
        val text: String?,
        val label: String?,
        val id: String?,
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val clickable: Boolean = false,
        val focused: Boolean = false,
        val selected: Boolean = false,
        val checked: Boolean? = null,
        val enabled: Boolean = true,
        val scrollable: Boolean = false,
    ) {
        /** True when a tap on this node would probably do something. */
        val looksTappable: Boolean get() = clickable || type in TAPPABLE_TYPES
    }

    /** Result of reading a dump. [reason] is set when the document could not be used. */
    data class Snapshot(
        val nodes: List<Node> = emptyList(),
        /** The package the screen belongs to, when the dump names it. */
        val packageName: String? = null,
        /** Set when the dump was empty, malformed or truncated; [nodes] is then unreliable. */
        val problem: String? = null,
        val truncated: Boolean = false,
    )

    /** Types the UI dump uses for things a person can press. */
    private val TAPPABLE_TYPES = setOf("Button", "ImageButton", "CheckBox", "RadioButton", "Switch", "Tab", "Chip")

    /** Node types worth showing: interactive, textual, or a labelled container. */
    private val INTERESTING_TYPES = setOf(
        "Button", "ImageButton", "CheckBox", "RadioButton", "Switch", "ToggleButton", "Tab", "Chip",
        "EditText", "TextView", "AutoCompleteTextView", "TextInputEditText",
        "Spinner", "SeekBar", "ProgressBar", "Image", "ImageView", "WebView", "ScrollView",
        "RecyclerView", "ListView", "ViewGroup", "FrameLayout", "LinearLayout", "Dialog",
    )

    /** Types that are pure layout scaffolding and only clutter the list. */
    private val NOISE_TYPES = setOf("View", "Space", "Guideline", "Divider", "ItemDecoration")

    /** A dump with more than this is summarised; a model cannot use thousands of lines. */
    const val MAX_NODES = 80

    /**
     * Reads [xml], the text of a `uiautomator dump`.
     *
     * [maxNodes] caps the list; the rest is reported as truncation rather than silently
     * dropped. Total nodes are still counted so the caller knows the screen is denser.
     */
    fun parse(xml: String?, maxNodes: Int = MAX_NODES): Snapshot {
        if (xml.isNullOrBlank()) {
            return Snapshot(problem = "The UI dump was empty. The screen may be protected, or the app draws its own surface (a game or a video).")
        }
        val trimmed = xml.trim()
        if (!trimmed.startsWith("<")) {
            // uiautomator prints an error sentence instead of XML when it cannot dump.
            return Snapshot(problem = "The UI dump did not return XML: ${trimmed.take(200)}")
        }
        val document = runCatching { javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
        }.newDocumentBuilder().parse(trimmed.byteInputStream()) }.getOrNull()
            ?: return Snapshot(problem = "The UI dump is not valid XML and was ignored.")
        val root = document.documentElement ?: return Snapshot(problem = "The UI dump has no root element.")

        // uiautomator writes the package on every node; the root often has none.
        val packageName = readAttr(root, "package")
            ?: runCatching {
                document.getElementsByTagName("node").item(0) as? org.w3c.dom.Element
            }.getOrNull()?.let { readAttr(it, "package") }
        val bounds = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")
        val nodes = mutableListOf<Node>()
        var total = 0
        var truncated = false

        // Iterative walk: a deep Compose tree can be thousands of frames deep.
        val stack = ArrayDeque<org.w3c.dom.Element>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val element = stack.removeLast()
            val children = element.childNodes
            // Push children in reverse so document order is preserved.
            for (i in children.length - 1 downTo 0) {
                (children.item(i) as? org.w3c.dom.Element)?.let { stack.add(it) }
            }
            val rawType = element.getAttribute("class").substringAfterLast('.')
            if (rawType.isEmpty() || rawType in NOISE_TYPES) continue
            val rect = bounds.find(element.getAttribute("bounds")) ?: continue
            val left = rect.groupValues[1].toIntOrNull() ?: continue
            val top = rect.groupValues[2].toIntOrNull() ?: continue
            val right = rect.groupValues[3].toIntOrNull() ?: continue
            val bottom = rect.groupValues[4].toIntOrNull() ?: continue
            val width = right - left
            val height = bottom - top
            // A node with no area cannot be tapped or read; the wrapper usually repeats it.
            if (width <= 0 || height <= 0) continue

            val text = element.getAttribute("text").trim().takeIf { it.isNotEmpty() }
            val label = element.getAttribute("content-desc").trim().takeIf { it.isNotEmpty() }
            val id = element.getAttribute("resource-id").trim().substringAfterLast('/').takeIf { it.isNotEmpty() }
            val clickable = element.getAttribute("clickable") == "true"
            val scrollable = element.getAttribute("scrollable") == "true"
            val interesting = rawType in INTERESTING_TYPES || clickable || text != null || label != null
            if (!interesting) continue
            // A plain container with nothing of its own adds a line and no information.
            if (rawType in setOf("ViewGroup", "FrameLayout", "LinearLayout") && !clickable && text == null && label == null) continue

            total++
            if (nodes.size >= maxNodes) { truncated = true; continue }
            nodes += Node(
                index = nodes.size,
                type = rawType,
                text = text,
                label = label,
                id = id,
                left = left, top = top, width = width, height = height,
                clickable = clickable,
                focused = element.getAttribute("focused") == "true",
                selected = element.getAttribute("selected") == "true",
                checked = readChecked(element),
                enabled = element.getAttribute("enabled").ifEmpty { "true" } != "false",
                scrollable = scrollable,
            )
        }

        if (nodes.isEmpty()) {
            return Snapshot(
                packageName = packageName,
                problem = "The UI dump had no readable elements. The app may draw its own surface, " +
                    "or the screen is a WebView with no accessibility labels.",
            )
        }
        return Snapshot(nodes = nodes, packageName = packageName, truncated = truncated, problem = null)
    }

    /** `true`/`false` when the dump says so, null when it is a node without a checked state. */
    private fun readChecked(element: org.w3c.dom.Element): Boolean? =
        when (element.getAttribute("checked")) {
            "true" -> true
            "false" -> false
            else -> null
        }

    private fun readAttr(element: org.w3c.dom.Element, name: String): String? =
        element.getAttribute(name).trim().takeIf { it.isNotEmpty() }

    /**
     * The compact listing the model reads.
     *
     * One line per element, in screen order. A line carries only what is set, and a
     * problem is stated in the open instead of leaving the model to guess why the list
     * is empty.
     */
    fun format(snapshot: Snapshot, packageName: String? = snapshot.packageName): String = buildString {
        val header = packageName ?: snapshot.packageName
        if (header != null) append("Screen of ").append(header).append('\n')
        snapshot.problem?.let {
            append(it).append('\n')
            if (snapshot.nodes.isEmpty()) return@buildString
        }
        if (snapshot.nodes.isEmpty()) return@buildString
        append(snapshot.nodes.size).append(" elements")
        if (snapshot.truncated) append(" (only the first ${snapshot.nodes.size} are shown; scroll or narrow the view)")
        append(":\n")
        for (node in snapshot.nodes) append(line(node)).append('\n')
        append("Tap with: input tap X Y and the element's centre (left+width/2, top+height/2).")
    }.trimEnd()

    /** One element, in the form `[3] Button "Sign up" id=signup at=120,440 200x60 enabled`. */
    fun line(node: Node): String = buildString {
        append('[').append(node.index).append("] ").append(node.type)
        node.text?.let { append(' ').append(quote(it)) }
        node.label?.takeIf { it != node.text }?.let { append(" label=").append(quote(it)) }
        node.id?.let { append(" id=").append(it) }
        append(" at=").append(node.left).append(',').append(node.top)
        append(' ').append(node.width).append('x').append(node.height)
        append(" centre=").append(node.left + node.width / 2).append(',').append(node.top + node.height / 2)
        if (node.focused) append(" focused")
        if (node.selected) append(" selected")
        when (node.checked) {
            true -> append(" checked")
            false -> Unit // an unchecked box is the default; printing it costs a token per row
            null -> Unit
        }
        if (!node.enabled) append(" disabled")
        if (node.scrollable) append(" scrollable")
        if (!node.looksTappable) append(" not-clickable")
    }

    private fun quote(value: String): String {
        val flat = value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")
        return "\"" + flat.take(80) + "\""
    }

    /**
     * The answer to "is this element on the screen?".
     *
     * Matching is on text, label and id, case-insensitively, and it says which element it
     * found and where, or that nothing matched — never a bare yes.
     */
    fun find(snapshot: Snapshot, query: String): String {
        val needle = query.trim()
        if (needle.isEmpty()) return "Give a word to look for."
        if (snapshot.problem != null && snapshot.nodes.isEmpty()) return snapshot.problem
        val matches = snapshot.nodes.filter { node ->
            listOfNotNull(node.text, node.label, node.id).any { it.contains(needle, ignoreCase = true) }
        }
        if (matches.isEmpty()) {
            val visible = snapshot.nodes.take(12).joinToString(", ") { it.text ?: it.label ?: it.type }
            return "No element matches \"$needle\". On screen: ${visible.ifEmpty { "(nothing readable)" }}"
        }
        return buildString {
            append(matches.size).append(" match")
            if (matches.size != 1) append("es")
            append(" for \"").append(needle).append("\":\n")
            for (node in matches.take(10)) append(line(node)).append('\n')
        }.trimEnd()
    }
}
