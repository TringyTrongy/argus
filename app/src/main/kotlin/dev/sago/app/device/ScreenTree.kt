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
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val children: List<UiNode> = emptyList(),
    val handle: Any? = null,
) {
    val area: Long get() = (right - left).toLong() * (bottom - top)
    val empty: Boolean get() = right <= left || bottom <= top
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
    /** The elements as the model reads them: "3. button: Subscribe". */
    fun outline(limit: Int = OUTLINE_CHARS): String = buildString {
        for (e in elements) {
            val line = "${e.n}. ${e.kind}: ${e.label}${e.state?.let { " ($it)" }.orEmpty()}\n"
            if (length + line.length > limit) break
            append(line)
        }
    }.trimEnd()

    companion object {
        const val OUTLINE_CHARS = 3000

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

        private const val MAX_ELEMENTS = 150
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
