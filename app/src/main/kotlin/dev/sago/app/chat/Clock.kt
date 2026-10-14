package dev.sago.app.chat

import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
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

    fun asks(question: String): Boolean = ASKS.containsMatchIn(question)

    /** What the model should know to answer [question], or null when it isn't about the time or date. */
    fun preface(question: String, now: ZonedDateTime = ZonedDateTime.now()): String? {
        if (!asks(question)) return null
        val here = "It is now ${spoken(now)} here (${now.zone.getDisplayName(TextStyle.FULL, Locale.US)})."
        val place = PLACE.find(question.trim())?.groupValues?.get(1)?.trim()?.lowercase()?.removePrefix("the ")
        val zone = place?.let { ALIASES[it] ?: CITIES[it] }?.let(ZoneId::of)
        val name = place?.let { p -> if (p.length <= 3) p.uppercase() else p.split(' ').joinToString(" ") { it.replaceFirstChar(Char::titlecase) } }
        val there = zone?.let { " In $name it is ${spoken(now.withZoneSameInstant(it))}." }.orEmpty()
        return "Clock (from the phone, exact): $here$there Answer from this clock."
    }

    private val TIME = DateTimeFormatter.ofPattern("h:mm a 'on' EEEE, d MMMM yyyy", Locale.US)

    private fun spoken(t: ZonedDateTime): String = TIME.format(t)
}
