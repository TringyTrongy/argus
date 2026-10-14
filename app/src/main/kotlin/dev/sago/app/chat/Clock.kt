package dev.sago.app.chat

import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The time and date come from the phone, not the model. The system prompt's time is fixed when a
 * chat starts (chats last up to an hour), and on the phone Gemma answered "what's the time?" with
 * "three fifteen fifty one" and, a turn later, that it has no real-time access. Questions about the
 * time or date get the clock, worked out for a named city, ahead of the question.
 */
object Clock {
    private val ASKS = Regex(
        """\b(what('s| is) the (time|date)|what time|time is it|time now|current time|the time in|what('s| is) the day|what day (is|was|will)|which day|today'?s date|what('s| is) today|date today|day (is it )?today)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PLACE = Regex("""\b(?:in|at)\s+([A-Za-z][A-Za-z .'-]{1,30}?)\s*(?:right now|now|today)?\s*[?.!]*$""", RegexOption.IGNORE_CASE)

    /** Countries and spellings that aren't a time-zone city name. */
    private val ALIASES = mapOf(
        "uk" to "Europe/London", "england" to "Europe/London", "britain" to "Europe/London",
        "us" to "America/New_York", "usa" to "America/New_York", "america" to "America/New_York", "new york city" to "America/New_York",
        "california" to "America/Los_Angeles", "san francisco" to "America/Los_Angeles", "seattle" to "America/Los_Angeles",
        "texas" to "America/Chicago", "dallas" to "America/Chicago", "houston" to "America/Chicago",
        "boston" to "America/New_York", "washington" to "America/New_York",
        "india" to "Asia/Kolkata", "delhi" to "Asia/Kolkata", "new delhi" to "Asia/Kolkata", "mumbai" to "Asia/Kolkata",
        "chennai" to "Asia/Kolkata", "bangalore" to "Asia/Kolkata", "bengaluru" to "Asia/Kolkata", "hyderabad" to "Asia/Kolkata",
        "japan" to "Asia/Tokyo", "china" to "Asia/Shanghai", "beijing" to "Asia/Shanghai", "germany" to "Europe/Berlin",
        "france" to "Europe/Paris", "spain" to "Europe/Madrid", "italy" to "Europe/Rome", "australia" to "Australia/Sydney",
        "canada" to "America/Toronto", "uae" to "Asia/Dubai", "abu dhabi" to "Asia/Dubai", "sri lanka" to "Asia/Colombo",
        "korea" to "Asia/Seoul", "south korea" to "Asia/Seoul", "russia" to "Europe/Moscow", "brazil" to "America/Sao_Paulo",
    )

    /** City name (lower case, spaces) to zone, from the platform's zone list: "london" to Europe/London. */
    private val CITIES: Map<String, String> by lazy {
        ZoneId.getAvailableZoneIds().filter { '/' in it && !it.startsWith("Etc") && !it.startsWith("SystemV") }
            .associateBy { it.substringAfterLast('/').replace('_', ' ').lowercase() }
    }

    /** Typed questions may carry a curly apostrophe ("what’s the time"). */
    fun asks(question: String): Boolean = ASKS.containsMatchIn(question.replace('’', '\''))

    private const val IN = """(?: (?:in|at) (?:the )?([a-z][a-z .'-]{1,30}?))?"""
    private val TIME_Q = Regex("""^(?:what(?:'s| is) the (?:current )?time|what time is it|what time it is|tell me the time|(?:the |current )?time|do you know (?:what time it is|the time))(?: now| right now)?$IN(?: now| right now)?$""", RegexOption.IGNORE_CASE)
    private val DATE_Q = Regex("""^(?:what(?:'s| is) (?:the date|today's date|the date today|today)|what date is it|today's date|(?:the )?date|tell me (?:the|today's) date)(?: today)?$""", RegexOption.IGNORE_CASE)
    private val DAY_Q = Regex("""^(?:what day is (?:it|today)|what(?:'s| is) the day|which day is (?:it|today))(?: today)?$""", RegexOption.IGNORE_CASE)

    /**
     * The whole answer to a plain "what's the time?" or "what's the date?", with no model: on the phone
     * the model took 1.2 s to say "The current time is 11:48 PM on Wednesday, October 14, 2026, in
     * Asia/Kolkata." Null for anything more (the model answers with [preface]).
     */
    fun answer(question: String, now: ZonedDateTime = ZonedDateTime.now()): String? {
        val q = dev.sago.app.device.Commands.core(question).trimEnd('.', '?', '!').trim()
        TIME_Q.matchEntire(q)?.let { m ->
            val place = m.groupValues[1].trim().lowercase()
            if (place.isEmpty()) return "It's ${HOUR.format(now)}."
            val zone = (ALIASES[place] ?: CITIES[place])?.let(ZoneId::of) ?: return null
            return "It's ${HOUR.format(now.withZoneSameInstant(zone))} in ${title(place)}."
        }
        if (DATE_Q.matches(q)) return "It's ${DATE.format(now)}."
        if (DAY_Q.matches(q)) return "It's ${DAY.format(now)}."
        return null
    }

    private fun title(place: String) = if (place.length <= 3) place.uppercase() else place.split(' ').joinToString(" ") { it.replaceFirstChar(Char::titlecase) }

    /** What the model should know to answer [question], or null when it isn't about the time or date. */
    fun preface(question: String, now: ZonedDateTime = ZonedDateTime.now()): String? {
        if (!asks(question)) return null
        // The zone's name, not its id: the model read "Asia/Kolkata" out.
        val zoneName = java.util.TimeZone.getTimeZone(now.zone).getDisplayName(false, java.util.TimeZone.LONG, Locale.US)
        val here = "It is now ${spoken(now)} here ($zoneName)."
        val place = PLACE.find(question.trim())?.groupValues?.get(1)?.trim()?.lowercase()?.removePrefix("the ")
        val zone = place?.let { ALIASES[it] ?: CITIES[it] }?.let(ZoneId::of)
        val name = place?.let(::title)
        val there = zone?.let { " In $name it is ${spoken(now.withZoneSameInstant(it))}." }.orEmpty()
        return "Clock (from the phone, exact): $here$there Answer from this clock, saying only what was asked."
    }

    private val TIME = DateTimeFormatter.ofPattern("h:mm a 'on' EEEE, d MMMM yyyy", Locale.US)
    private val HOUR = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val DATE = DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale.US)
    private val DAY = DateTimeFormatter.ofPattern("EEEE", Locale.US)

    private fun spoken(t: ZonedDateTime): String = TIME.format(t)
}
