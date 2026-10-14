package dev.sago.app.device

import kotlin.math.max
import kotlin.math.min

/** Something to do on the phone rather than a question for the model. */
sealed interface Command {
    /** [strict]: "open X" names an app for sure; "go to X" may be a question ("go to bed"), so no match means no command. */
    data class Open(val name: String, val strict: Boolean) : Command
    /** [search]: "open YouTube and search for cats", "search for cats on YouTube". */
    data class SearchIn(val app: String, val query: String) : Command
    /** [play]: "play the second video", said back as "Playing", not "Tapped". */
    data class Tap(val target: String, val play: Boolean = false) : Command
    /** "Play despacito": the thing on screen by that name if there is one, else a YouTube search. */
    data class Play(val what: String) : Command
    data class Type(val text: String, val into: String?, val submit: Boolean) : Command
    data class Scroll(val direction: Direction) : Command
    data class Nav(val action: NavAction) : Command
}

enum class Direction { UP, DOWN, LEFT, RIGHT }

enum class NavAction { BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, SCREENSHOT, LOCK }

/**
 * Turns a transcript into a [Command] when it is one, by rules: they take well under a millisecond,
 * where asking the model costs a second and gets "open YouTube" wrong now and then.
 */
object Commands {
    private val I = RegexOption.IGNORE_CASE
    private val LEAD = Regex("""^\s*((hey|hi|okay|ok)\s+)?(sago[,.!]?\s+)?((ok(ay)?|so|now|alright|and)[,.]?\s+)?(please\s+|can you\s+|could you\s+|would you\s+|will you\s+|i want you to\s+|i'd like you to\s+|go ahead and\s+|just\s+)*""", I)
    private val TAIL = Regex("""(\s+(for me|please|now|right now|quickly))*\s*[.!?]*\s*$""", I)

    private val BACK = Regex("""^((go|navigate|move|take me) )?back( a page| one page| a screen| one screen)?$|^((go|take me) )?(back )?to the (previous|last) (page|screen)$|^(the )?previous (page|screen)$|^(press|tap|hit|click) (the )?back( button)?$""", I)
    /** "Go back to the home screen" said nothing but "Going back to the home screen." on the phone: the model's words, nothing done. */
    private val HOME = Regex("""^(go|head|take me|get me|bring me|return|navigate|switch)( back)?( to)?( the)? home( screen)?$|^(the )?home( screen)?$|^(press|tap|hit|click) (the )?home( button)?$|^(close|exit|leave|quit) (this|the|this app|the app|it|the current app)$|^minimi[sz]e (this|it|the app)$""", I)
    private val RECENTS = Regex("""^(show|open)( me)? (my |the )?recent( apps| applications|s)?$|^(switch|change) apps$""", I)
    private val NOTIFICATIONS = Regex("""^(show|open|pull down|check)( me)? (my |the )?notifications?( shade| panel)?$""", I)
    private val QUICK = Regex("""^(open|show|pull down) (the )?quick settings( panel)?$""", I)
    private val SCREENSHOT = Regex("""^(take|grab|capture) a screen ?shot( of (this|the screen|my screen))?$|^screen ?shot( this)?$""", I)
    private val LOCK = Regex("""^lock (the |my )?(screen|phone|device)$""", I)

    private val SCROLL = Regex("""^(scroll|swipe|move|go|page)( the page| it)? (up|down|left|right)( a bit| a little| more)?$""", I)
    private val TAP = Regex("""^(click|tap|press|hit|select|choose|touch|push)( on| at)? (.+)$""", I)
    private val TYPE = Regex("""^type (.+?)(?: (?:in|into|in the|into the|on the) (.+?))?( and (press enter|hit enter|enter|search|send|submit|go))?$""", I)
    /** "Type 2 diabetes", "types of": not typing. */
    private val NOT_TYPING = Regex("""^types?\s+(of|\d|one|two|1|2|i|ii)\b""", I)
    private val SEARCH_IN = Regex("""^(?:search|look) (?:for )?(.+?) (?:on|in|using) (youtube|you tube|google maps|maps|play store|the play store|spotify|amazon|flipkart|chrome)$""", I)
    private val OPEN_SEARCH = Regex("""^(?:open|launch|go to) (.+?) and (?:search|look) (?:for )?(.+)$""", I)
    /** "Play the second video": something on screen, by its place in the list. */
    private val PLAY_NTH = Regex("""^(?:play|watch|open|start) ((?:the )?(?:first|second|third|fourth|fifth|sixth|last|top|next|1st|2nd|3rd|4th|5th)(?: one| video| song| result| episode| track| clip| item| link| short)?)$""", I)
    private val PLAY_IN = Regex("""^(?:play|watch|listen to|put on) (.+?) (?:on|in|using) (youtube|you tube|youtube music|spotify)$""", I)
    private val PLAY = Regex("""^(?:play|put on|listen to) (?:me |us )?(.+)$""", I)
    /** "Play a game with me", "play along": not something to look up. */
    private val NOT_PLAY = Regex("""^(a game|games|a quiz|trivia|with|along|around|20 questions|twenty questions|rock|dumb|hard to get)\b""", I)
    private val OPEN = Regex("""^(open|launch|start|run|load|fire up|bring up|switch to|go to)( up)? (the )?(.+?)( app| application)?$""", I)

    /** The question with its "hey Sago, can you" and "for me, please" taken off. */
    fun core(question: String): String = question.replace('’', '\'').replace(LEAD, "").replace(TAIL, "").trim()

    fun parse(question: String): Command? {
        val q = core(question)
        if (q.isEmpty() || q.split(' ').size > 14) return null
        when {
            BACK.matches(q) -> return Command.Nav(NavAction.BACK)
            HOME.matches(q) -> return Command.Nav(NavAction.HOME)
            RECENTS.matches(q) -> return Command.Nav(NavAction.RECENTS)
            NOTIFICATIONS.matches(q) -> return Command.Nav(NavAction.NOTIFICATIONS)
            QUICK.matches(q) -> return Command.Nav(NavAction.QUICK_SETTINGS)
            SCREENSHOT.matches(q) -> return Command.Nav(NavAction.SCREENSHOT)
            LOCK.matches(q) -> return Command.Nav(NavAction.LOCK)
        }
        SCROLL.matchEntire(q)?.let { m ->
            return Command.Scroll(Direction.valueOf(m.groupValues[3].uppercase()))
        }
        TAP.matchEntire(q)?.let { m ->
            val target = m.groupValues[3].trim()
            // "Press release" is a phrase, not a button.
            if (target.isNotEmpty() && !target.startsWith("release")) return Command.Tap(target)
        }
        PLAY_NTH.matchEntire(q)?.let { m -> return Command.Tap(m.groupValues[1], play = true) }
        PLAY_IN.matchEntire(q)?.let { m -> return Command.SearchIn(m.groupValues[2].trim(), m.groupValues[1].trim()) }
        PLAY.matchEntire(q)?.let { m ->
            val what = m.groupValues[1].trim()
            if (what.isNotEmpty() && !NOT_PLAY.containsMatchIn(what)) return Command.Play(what)
        }
        if (!NOT_TYPING.containsMatchIn(q)) TYPE.matchEntire(q)?.let { m ->
            return Command.Type(m.groupValues[1].trim(), m.groupValues[2].trim().ifEmpty { null }, submit = m.groupValues[3].isNotEmpty())
        }
        SEARCH_IN.matchEntire(q)?.let { m -> return Command.SearchIn(m.groupValues[2].trim(), m.groupValues[1].trim()) }
        OPEN_SEARCH.matchEntire(q)?.let { m -> return Command.SearchIn(m.groupValues[1].trim().removePrefix("the "), m.groupValues[2].trim()) }
        OPEN.matchEntire(q)?.let { m ->
            val verb = m.groupValues[1].lowercase()
            val name = m.groupValues[4].trim()
            // "Start a timer", "open a new tab": not app names.
            if (name.isEmpty() || Regex("""^(a|an|my|some)\s""", I).containsMatchIn(name)) return null
            return Command.Open(name, strict = verb == "open" || verb == "launch")
        }
        return null
    }

    /** Says "screen" outright, or can only mean it. */
    private val NAMES_SCREEN = Regex(
        """\b(my|this) (screen|display)\b|\bon (the )?screen\b|\bwhat (am i|i['’]?m|i am) (looking at|seeing|reading)\b|\bwhat do you see\b|\bwhat can you see\b|\bwhat('s| is) in front of me\b""",
        I,
    )
    /** Points at something without saying where: the screen if Sago can see it, else an ordinary question. */
    private val POINTS = Regex(
        """\b(this|the current) (app|page|message|error|notification|email|post|article|chat)\b|\bread (this|it|that) (out|to me)\b|\bwhat does (this|it) say\b|\bwhat does this mean\b|\bwhat('s| is) (this|that)\s*[?.]*$""",
        I,
    )

    /** The question is about what is on the screen, so it needs a look at it. */
    fun aboutScreen(question: String): Boolean = NAMES_SCREEN.containsMatchIn(question) || POINTS.containsMatchIn(question)

    /** The question can only be about the screen: with no way to see it, say so rather than guess. */
    fun namesScreen(question: String): Boolean = NAMES_SCREEN.containsMatchIn(question)
}

/** How well a spoken name fits a label on screen or an app's name, 0 to 100. Tolerant of speech-to-text spellings. */
object Match {
    /** Words that say what kind of thing it is, not which one. */
    private val NOISE = setOf("the", "a", "an", "on", "button", "link", "icon", "tab", "option", "item", "app", "application", "one")

    fun norm(s: String): String = s.lowercase().replace(NON_WORD, "")

    fun words(s: String): List<String> = s.lowercase().split(NON_WORD).filter { it.isNotBlank() }

    fun score(query: String, label: String): Int {
        val qw = words(query).filter { it !in NOISE }.ifEmpty { words(query) }
        val lw = words(label)
        val q = qw.joinToString("")
        val l = lw.joinToString("")
        if (q.isEmpty() || l.isEmpty()) return 0
        if (q == l) return 100
        // "Subscribe" in "Subscribe to Veritasium": every spoken word is there, as a word.
        if (qw.all { it in lw }) return 92 - min(22, (lw.size - qw.size) * 3)
        // "WhatsApp" heard as "what's app", "YouTube" as "you tube".
        if (q.length >= 4 && l.startsWith(q)) return 85
        if (l.length >= 4 && q.startsWith(l)) return 78
        val d = levenshtein(q, l)
        if (q.length >= 4 && d <= max(1, q.length / 6)) return 82
        val hits = qw.count { w -> lw.any { it == w || (w.length >= 4 && it.length >= 4 && levenshtein(w, it) <= 1) } }
        return if (hits == 0) 0 else 30 + 40 * hits / qw.size
    }

    /** The best-scoring item at or above [threshold]; ties go to the shorter label (the more specific one). */
    fun <T> best(query: String, items: List<T>, threshold: Int = 75, label: (T) -> String): T? =
        items.map { it to score(query, label(it)) }
            .filter { it.second >= threshold }
            .maxWithOrNull(compareBy<Pair<T, Int>> { it.second }.thenByDescending { label(it.first).length })
            ?.first

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")
}
