package dev.argus.app.assist

import android.app.assist.AssistStructure
import android.text.InputType
import android.view.View

/** The readable text of the app on screen, from the assist structure the system hands the session. */
object ScreenText {
    private const val LIMIT = 4000

    fun from(structure: AssistStructure?): String? {
        structure ?: return null
        val out = LinkedHashSet<String>()
        for (i in 0 until structure.windowNodeCount) walk(structure.getWindowNodeAt(i).rootViewNode, out)
        return out.joinToString("\n").take(LIMIT).ifBlank { null }
    }

    private fun walk(node: AssistStructure.ViewNode?, out: MutableSet<String>) {
        node ?: return
        if (node.visibility != View.VISIBLE) return
        if (!isPassword(node)) {
            val text = node.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) out += text
            else node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() && node.childCount == 0 }?.let { out += it }
        }
        for (i in 0 until node.childCount) walk(node.getChildAt(i), out)
    }

    /** Never read password fields, even if an app exposes them. */
    private fun isPassword(node: AssistStructure.ViewNode): Boolean {
        val cls = node.inputType and InputType.TYPE_MASK_CLASS
        val variation = node.inputType and InputType.TYPE_MASK_VARIATION
        // Variation values overlap between classes (number password == text URI), so check the class too.
        return when (cls) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }
}
