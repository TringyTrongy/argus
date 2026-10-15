package dev.sago.app.device

/**
 * A plain copy of one node of the screen's accessibility tree: what Sago lists and matches
 * against, with no Android types, so the listing is tested on the JVM. [handle] is the live node.
 */
class UiNode(
    val text: String? = null,
    val desc: String? = null,
    val hint: String? = null,
    val cls: String = "",
    val clickable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val password: Boolean = false,
    val state: String? = null,
    /** The view's resource name without its package ("search_query"): a hint at what an unlabelled thing is. */
    val id: String? = null,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val children: List<UiNode> = emptyList(),
    val handle: Any? = null,
) {
    val area: Long get() = (right - left).toLong() * (bottom - top)
    val empty: Boolean get() = right <= left || bottom <= top

    fun inside(o: UiNode): Boolean = left >= o.left && right <= o.right && top >= o.top && bottom <= o.bottom
}

/**
 * One thing on screen the user can name: a button, a text, a field. [n] counts from 1 in reading
 * order. [parts]: the labelled things inside a tappable one that took its label from them.
 */
class Element(
    val n: Int, val kind: String, val label: String, val state: String?, val clickable: Boolean, val editable: Boolean, val node: UiNode,
    val parts: List<Pair<String, UiNode>> = emptyList(),
)

/** What is on screen in the app the user is looking at (Sago's own overlay left out). */
class Screen(val app: String, val pkg: String, val windowId: Int, val elements: List<Element>, val scrollables: List<UiNode>) {
    /** The elements as the model reads them: "3. button: Subscribe". [ids]: with the view's id, for picking. */
    fun outline(limit: Int = OUTLINE_CHARS, ids: Boolean = false): String = buildString {
        for (e in elements) {
            val id = e.node.id?.takeIf { ids }?.let { " [$it]" }.orEmpty()
            val line = "${e.n}. ${e.kind}: ${e.label}${e.state?.let { " ($it)" }.orEmpty()}$id\n"
            if (length + line.length > limit) break
            append(line)
        }
    }.trimEnd()

    /**
     * "The second video", "the first result": the nth of the screen's big tappable things (cards, list
     * rows) in reading order, so a card's channel icon or menu button doesn't count. Null if [target]
     * has no position in it.
     */
    fun nth(target: String): Element? {
        val m = ORDINAL.find(target) ?: return null
        val tappable = elements.filter { it.clickable && !it.editable }
        // Something covering most of the screen is a container, not an item.
        val screenArea = elements.maxOfOrNull { it.node.right }?.let { w -> w.toLong() * (elements.maxOf { it.node.bottom }) } ?: return null
        // Items are counted in the main list when there is one: the search box above Settings' list isn't its first option.
        val list = scrollables.maxByOrNull { it.area }
        // "The first video" isn't the ad YouTube puts above the results, nor any button inside that ad.
        val ads = elements.filter { AD.containsMatchIn(it.label) }.map { it.node }
        val sized = tappable.filter { e ->
            e.node.area < screenArea / 2 && ads.none { e.node.inside(it) } &&
                (list == null || e.node.inside(list))
        }
        val biggest = sized.maxOfOrNull { it.node.area } ?: return null
        val items = sized.filter { it.node.area * 10 >= biggest * 4 }
        return when (val w = m.groupValues[1].lowercase()) {
            "last" -> items.lastOrNull()
            else -> items.getOrNull(ORDINALS.indexOfFirst { w in it.split('|') })
        }
    }

    /** The search field: a text box about searching, else the screen's only text box, else a search button. */
    fun searchField(): Element? = searchBox() ?: elements.singleOrNull { it.editable } ?: searchButton()

    /**
     * A text box for searching, and only that: in a chat the only text box is the message, and "search
     * for cats" must not send "cats".
     */
    fun searchBox(): Element? = elements.firstOrNull { it.editable && (it.label.contains("search", ignoreCase = true) || it.node.id?.contains("search") == true) }

    /** A button that opens the search ("Search", the magnifier), not voice search. */
    fun searchButton(): Element? = elements.firstOrNull { it.clickable && !it.editable && it.node.id?.let(SEARCH_ID::containsMatchIn) == true }
        ?: elements.filter { it.clickable && !it.editable && it.label.contains("search", ignoreCase = true) && !it.label.contains("voice", ignoreCase = true) }.minByOrNull { it.label.length }

    companion object {
        const val OUTLINE_CHARS = 3000

        private val ORDINALS = listOf("first|1st|top", "second|2nd", "third|3rd", "fourth|4th", "fifth|5th", "sixth|6th", "seventh|7th", "eighth|8th")
        private val ORDINAL = Regex(
            """\b(first|1st|top|second|2nd|third|3rd|fourth|4th|fifth|5th|sixth|6th|seventh|7th|eighth|8th|last)\s+(video|result|item|post|link|article|song|track|story|one|email|mail|message|chat|conversation|option|row|entry|listing|product|reel|short|news|headline|card)s?\b""",
            RegexOption.IGNORE_CASE,
        )
        private val AD = Regex("""^(Sponsored|Promoted|Ad)\b|\b(Sponsored|Promoted)\s*[–·•-]""")
        private val SEARCH_ID = Regex("""search.*(query|box|bar|field|src|edit|text|input|plate)|^search$""")
        /** "Tap the search bar". */
        val SEARCH_TARGET = Regex("""^(the )?(search|search ?bar|search box|search field)$""", RegexOption.IGNORE_CASE)

        /** Lists [root]'s elements in reading order. */
        fun of(app: String, pkg: String, windowId: Int, root: UiNode): Screen {
            val elements = ArrayList<Element>()
            val scrollables = ArrayList<UiNode>()
            collect(root, elements, scrollables, inside = false, depth = 0)
            return Screen(app, pkg, windowId, elements, scrollables)
        }

        /**
         * [part] has a neighbour beside it, not above or below: separate things in a grid (a widget's
         * apps), not a row's title and summary, where tapping the row itself is surer.
         */
        fun sideBySide(part: UiNode, all: List<UiNode>): Boolean = all.any { o ->
            o !== part && (o.right <= part.left || o.left >= part.right) &&
                minOf(o.bottom, part.bottom) - maxOf(o.top, part.top) > (part.bottom - part.top) / 2
        }

        /** YouTube's Subscriptions feed held more than 150 before the tab bar at the bottom ("go to the Shorts tab"). */
        private const val MAX_ELEMENTS = 400
        private const val LABEL_CHARS = 100

        /**
         * A tappable thing with no text of its own (a video card, a list row) takes the text inside it
         * as its label, as TalkBack reads it, and that text isn't listed again.
         */
        private fun collect(node: UiNode, out: MutableList<Element>, scrollables: MutableList<UiNode>, inside: Boolean, depth: Int) {
            if (depth > 60 || out.size >= MAX_ELEMENTS || node.empty) return
            if (node.scrollable) scrollables += node
            val own = ownLabel(node)
            if (node.clickable || node.checkable || node.editable) {
                val parts = if (own == null) inner(node) else emptyList()
                val label = own ?: parts.joinToString(", ") { it.first }.ifEmpty { null }
                if (!label.isNullOrBlank()) out += Element(out.size + 1, kind(node), label.take(LABEL_CHARS), state(node), clickable = true, editable = node.editable, node = node, parts = parts)
                for (c in node.children) collect(c, out, scrollables, inside = true, depth + 1)
                return
            }
            // Text inside a tappable thing is already its label.
            if (own != null && !inside) out += Element(out.size + 1, kind(node), own.take(LABEL_CHARS), state(node), clickable = false, editable = false, node = node)
            for (c in node.children) collect(c, out, scrollables, inside, depth + 1)
        }

        private val SPACE = Regex("""\s+""")

        private fun ownLabel(n: UiNode): String? {
            if (n.password) return null
            return (n.text ?: n.desc ?: n.hint)?.replace(SPACE, " ")?.trim()?.ifEmpty { null }
        }

        /** The labelled things inside a tappable thing that has no text of its own, up to the next tappable thing. */
        private fun inner(n: UiNode): List<Pair<String, UiNode>> {
            val parts = ArrayList<Pair<String, UiNode>>()
            fun walk(x: UiNode, depth: Int) {
                if (depth > 16 || parts.size >= 8 || x.empty) return
                if (x !== n && (x.clickable || x.editable)) return
                if (x !== n) ownLabel(x)?.let { l -> if (parts.none { it.first == l }) parts += l to x }
                for (c in x.children) walk(c, depth + 1)
            }
            walk(n, 0)
            return parts
        }

        private fun kind(n: UiNode): String {
            val cls = n.cls.substringAfterLast('.')
            return when {
                n.editable || cls == "EditText" -> "text field"
                cls == "Switch" || cls == "SwitchCompat" || cls == "SwitchMaterial" -> "switch"
                cls == "CheckBox" -> "checkbox"
                cls == "RadioButton" -> "radio button"
                cls == "SeekBar" -> "slider"
                cls == "ImageView" && !n.clickable -> "image"
                n.clickable || cls.endsWith("Button") -> "button"
                else -> "text"
            }
        }

        private fun state(n: UiNode): String? = n.state?.ifBlank { null } ?: if (n.checkable) (if (n.checked) "on" else "off") else null
    }
}
