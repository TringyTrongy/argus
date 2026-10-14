package dev.sago.app.net

import java.time.LocalDate

/** How fresh results must be; maps to each backend's recency filter. */
enum class Recency(val days: Int) { DAY(1), WEEK(7), MONTH(31), YEAR(366) }

enum class Route {
    /** Facts that change: search before the model answers. */
    FORCE,
    /** Device actions, maths, chit-chat, questions about the screen: never search. */
    FORBID,
    /** Let the model decide through the web_search tool. */
    AMBIGUOUS,
}

/**
 * Rules first, model second, biased towards searching (research/sago-stack.md §7). Runs on the
 * transcript in well under a millisecond.
 */
object FreshnessRouter {

    private fun words(vararg w: String) = Regex("""\b(${w.joinToString("|")})\b""", RegexOption.IGNORE_CASE)

    private val EXPLICIT = words("search", "look up", "google", "on the (web|internet)", "online", "browse")
    private val VOLATILE = words(
        "today", "tonight", "tomorrow", "yesterday", "now", "right now", "currently", "current", "latest", "recent(ly)?",
        "news", "headlines?", "this (week|month|year|weekend)", "last (night|week|month)",
        "score", "scores", "match", "won", "wins?", "winner", "standings", "results?", "final",
        "weather", "rain(ing)?", "forecast", "temperature", "humid(ity)?",
        "price", "prices", "cost of", "stock", "shares?", "share price", "exchange rate", "rate of", "bitcoin", "crypto", "petrol", "gold rate",
        "election", "elected", "president", "prime minister", "chief minister", "ceo", "minister", "governor", "mayor",
        "release date", "released", "launch(ed)?", "version", "update", "traffic", "open now", "live",
        "announce(d|ment|ments|s)?", "new features?", "what's new", "features of", "specs", "specifications", "changes in",
        // A product with a version number is likely newer than the model: asked about Android 17, it
        // answered from memory about Android 7.
        "(android|ios|ipados|macos|windows|iphone|pixel|galaxy s|gemini|gpt|claude|chatgpt|llama|playstation|xbox) ?\\d+",
    )
    private val YEAR = Regex("""\b(20\d{2})\b""")

    private val ACTIONS = words("set (a|an|the)? ?(timer|alarm|reminder)", "remind me", "open", "call", "text", "turn (on|off)", "play")
    private val MATHS = Regex("""(\d+\s*[-+*/x×÷^%]\s*\d+)|\b(calculate|what is \d|square root|percent of)\b""", RegexOption.IGNORE_CASE)
    private val CHAT = Regex("""^\s*(hi|hello|hey|thanks|thank you|good (morning|night|evening)|how are you|tell me a joke|who are you)\b""", RegexOption.IGNORE_CASE)
    private val TRANSLATE = words("translate", "how do you say", "in tamil", "in hindi", "in french")
    private val SCREEN = words("this screen", "my screen", "on screen", "this page", "this message", "this error", "this mean")

    fun route(question: String, hasScreen: Boolean = false, today: LocalDate = LocalDate.now()): Route {
        val q = question.trim()
        if (q.isEmpty()) return Route.FORBID
        if (EXPLICIT.containsMatchIn(q)) return Route.FORCE
        if (hasScreen || SCREEN.containsMatchIn(q) || dev.sago.app.device.Commands.namesScreen(q)) return Route.FORBID
        // The time and date come from the phone's clock ("now" and "today" would otherwise force a search).
        if (dev.sago.app.chat.Clock.asks(q)) return Route.FORBID
        if (CHAT.containsMatchIn(q) || ACTIONS.find(q)?.range?.first == 0 || MATHS.containsMatchIn(q) || TRANSLATE.containsMatchIn(q)) return Route.FORBID
        if (VOLATILE.containsMatchIn(q)) return Route.FORCE
        if (YEAR.findAll(q).any { it.value.toInt() >= 2025 && it.value.toInt() <= today.year + 1 }) return Route.FORCE
        return Route.AMBIGUOUS
    }

    /** How recent results should be, from the cues in the question; null for no filter. */
    fun recency(question: String): Recency? = when {
        words("today", "tonight", "now", "right now", "live", "score", "scores", "weather", "rain(ing)?", "forecast", "temperature", "traffic", "open now", "stock", "price", "prices", "exchange rate", "yesterday", "last night").containsMatchIn(question) -> Recency.DAY
        words("this week", "this weekend", "last week", "news", "headlines?", "latest", "recent(ly)?").containsMatchIn(question) -> Recency.WEEK
        words("this month", "last month").containsMatchIn(question) -> Recency.MONTH
        words("this year").containsMatchIn(question) -> Recency.YEAR
        else -> null
    }

    private val FILLER = Regex(
        """^\s*(hey|ok|okay)?\s*(sago)?[,!.]?\s*(can you|could you|please|would you)?\s*(tell me|let me know|search( the web)? for|look up|google|find out)?\s*""",
        RegexOption.IGNORE_CASE,
    )

    /** A search query: the question without its preamble, at most 12 words, no trailing punctuation. */
    fun query(question: String): String =
        question.replace(FILLER, "").replace(Regex("""[?!.]+$"""), "").trim()
            .split(Regex("""\s+""")).filter { it.isNotBlank() }.take(12).joinToString(" ")
}
