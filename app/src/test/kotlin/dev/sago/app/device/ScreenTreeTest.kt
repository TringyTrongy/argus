package dev.sago.app.device

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.w3c.dom.Element as XmlElement
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ScreenTreeTest {

    private fun box(l: Int, t: Int, r: Int, b: Int, text: String? = null, desc: String? = null, cls: String = "android.widget.TextView",
                    clickable: Boolean = false, editable: Boolean = false, kids: List<UiNode> = emptyList()) =
        UiNode(text = text, desc = desc, cls = cls, clickable = clickable, editable = editable, left = l, top = t, right = r, bottom = b, children = kids)

    @Test fun cardsTakeTheirTextAsLabel() {
        val card = box(0, 100, 1000, 400, cls = "android.view.ViewGroup", clickable = true, kids = listOf(
            box(0, 100, 1000, 300, desc = "Thumbnail", cls = "android.widget.ImageView"),
            box(0, 300, 900, 350, text = "Funny cats compilation"),
            box(0, 350, 900, 400, text = "Cat World · 2M views"),
            box(900, 300, 1000, 400, desc = "More actions", cls = "android.widget.ImageButton", clickable = true),
        ))
        val root = box(0, 0, 1000, 2000, cls = "android.widget.FrameLayout", kids = listOf(
            box(0, 0, 800, 100, text = "Search YouTube", cls = "android.widget.EditText", clickable = true, editable = true),
            box(800, 0, 1000, 100, desc = "Voice search", cls = "android.widget.ImageButton", clickable = true),
            card,
            box(0, 1900, 1000, 2000, text = "Home"),
            box(0, 0, 0, 0, text = "Hidden"),
        ))
        val s = Screen.of("YouTube", "com.google.android.youtube", 1, root)
        assertEquals(
            listOf(
                "1. text field: Search YouTube",
                "2. button: Voice search",
                "3. button: Thumbnail, Funny cats compilation, Cat World · 2M views",
                "4. button: More actions",
                "5. text: Home",
            ).joinToString("\n"),
            s.outline(),
        )
        assertEquals(3, Match.best("funny cats compilation", s.elements.filter { it.clickable }) { it.label }?.n)
        assertEquals(2, Match.best("voice search button", s.elements.filter { it.clickable }) { it.label }?.n)
    }

    @Test fun countsVideosPastTheAd() {
        // YouTube's results for "lofi music" on the phone: an ad first, with an unlabelled row inside it.
        val ad = box(0, 337, 1272, 1500, desc = "Sponsored – Try Amazon Music Unlimited", cls = "android.view.ViewGroup", clickable = true, kids = listOf(
            box(0, 1100, 1272, 1380, cls = "android.view.ViewGroup", clickable = true),
            box(42, 1400, 622, 1490, desc = "Watch", cls = "android.view.ViewGroup", clickable = true),
        ))
        val first = box(0, 1520, 1272, 2100, desc = "1 A.M Study Session – 1 hour, 1 minute", cls = "android.view.ViewGroup", clickable = true)
        val second = box(0, 2120, 1272, 2700, desc = "study with me [pomodoro] – 3 hours", cls = "android.view.ViewGroup", clickable = true)
        val list = UiNode(cls = "androidx.recyclerview.widget.RecyclerView", scrollable = true, left = 0, top = 309, right = 1272, bottom = 2772, children = listOf(ad, first, second))
        val s = Screen.of("YouTube", "com.google.android.youtube", 1, box(0, 0, 1272, 2772, cls = "android.widget.FrameLayout", kids = listOf(list)))
        assertEquals("1 A.M Study Session – 1 hour, 1 minute", s.nth("the first video")?.label)
        assertEquals("study with me [pomodoro] – 3 hours", s.nth("the second video")?.label)
    }

    /**
     * Development check on real screens: `adb shell uiautomator dump` files in the folder named by
     * SAGO_DUMPS are listed as Sago would read them. Skipped otherwise; the dumps hold personal data
     * and never go in the repo.
     */
    @Test fun listsRealScreens() {
        val dir = System.getenv("SAGO_DUMPS")?.let(::File)
        assumeTrue(dir != null && dir.isDirectory)
        for (f in dir!!.listFiles { it -> it.extension == "xml" }!!.sorted()) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
            val root = (doc.documentElement.getElementsByTagName("node").item(0) as XmlElement).let(::fromXml)
            val s = Screen.of(f.nameWithoutExtension, "", 0, root)
            println("==== ${f.name}: ${s.elements.size} elements, ${s.outline().length} chars\n${s.outline()}\n")
            File(dir, "${f.nameWithoutExtension}.outline.txt").writeText(s.outline(ids = true))
            System.getenv("SAGO_TAPS")?.split("|")?.forEach { said ->
                val rule = (if (Screen.SEARCH_TARGET.matches(said)) s.searchField() else null) ?: s.nth(said)
                if (rule != null) { println("tap \"$said\" -> rule ${rule.n}. ${rule.label}"); return@forEach }
                val hit = Match.best(said, s.elements.filter { it.clickable }) { it.label } ?: Match.best(said, s.elements, threshold = 80) { it.label }
                val part = hit?.parts?.takeIf { it.size > 1 }?.let { p -> Match.best(said, p, threshold = 78) { it.first } }?.takeIf { p -> Screen.sideBySide(p.second, hit.parts.map { it.second }) }
                println("tap \"$said\" -> ${hit?.let { "${it.n}. ${it.label}" } ?: "model picks"}${part?.let { " at part \"${it.first}\" [${it.second.left},${it.second.top}]" }.orEmpty()}")
            }
        }
    }

    private fun fromXml(e: XmlElement): UiNode {
        val b = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""").find(e.getAttribute("bounds"))!!.groupValues.drop(1).map { it.toInt() }
        val kids = (0 until e.childNodes.length).map { e.childNodes.item(it) }.filterIsInstance<XmlElement>().map(::fromXml)
        fun attr(n: String) = e.getAttribute(n).ifEmpty { null }
        val cls = e.getAttribute("class")
        return UiNode(
            text = attr("text"), desc = attr("content-desc"), hint = attr("hint"), cls = cls,
            clickable = e.getAttribute("clickable") == "true", checkable = e.getAttribute("checkable") == "true", checked = e.getAttribute("checked") == "true",
            editable = cls.endsWith("EditText"), scrollable = e.getAttribute("scrollable") == "true", password = e.getAttribute("password") == "true",
            id = attr("resource-id")?.substringAfter(":id/"),
            left = b[0], top = b[1], right = b[2], bottom = b[3], children = kids,
        )
    }
}
