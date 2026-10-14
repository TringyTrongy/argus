package dev.sago.app.device

import java.time.LocalTime

/** Numbers, lengths of time and clock times as speech-to-text writes them: "5 minutes", "twenty five", "6:30 a.m.". */
object Spoken {
    private val UNITS = mapOf(
        "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8,
        "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15,
        "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19, "a" to 1, "an" to 1,
    )
    private val TENS = mapOf("twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90)

    /** "5", "twenty five", "twenty-five", "a": the number, or null. */
    fun number(s: String): Int? {
        val t = s.trim().lowercase().replace('-', ' ')
        t.toIntOrNull()?.let { return it }
        val w = t.split(' ').filter { it.isNotBlank() }
        return when (w.size) {
            1 -> UNITS[w[0]] ?: TENS[w[0]]
            2 -> TENS[w[0]]?.let { tens -> UNITS[w[1]]?.takeIf { it in 1..9 }?.let { tens + it } }
            else -> null
        }
    }

    private val PART = Regex("""(\d+|[a-z]+(?:[ -][a-z]+)?)\b\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\b""")
    private val JOINERS = Regex("""\b(and|,)\b|,""")

    /** "5 minutes", "1 hour and 30 minutes", "half an hour", "90 seconds": in seconds, or null if it isn't only a length of time. */
    fun duration(text: String): Int? {
        var t = text.lowercase().trim().trimEnd('.', '!', '?')
            .replace("an hour and a half", "90 minutes").replace("one and a half hours", "90 minutes").replace("half an hour", "30 minutes")
            .replace("a minute and a half", "90 seconds").replace("half a minute", "30 seconds")
            .replace(Regex("""(\d+) and a half (hours?|minutes?)""")) { m -> "${m.groupValues[1].toInt() * 60 + 30} ${if (m.groupValues[2].startsWith("hour")) "minutes" else "seconds"}" }
        var total = 0
        var found = false
        for (m in PART.findAll(t)) {
            val n = number(m.groupValues[1]) ?: return null
            total += n * when (m.groupValues[2].first()) { 'h' -> 3600; 'm' -> 60; else -> 1 }
            found = true
        }
        // Nothing else may be left over: "5 minutes to midnight" is not a timer length.
        t = t.replace(PART, " ").replace(JOINERS, " ")
        return if (found && t.isBlank() && total > 0) total else null
    }

    /** How a length of time is said back: "5 minutes", "1 hour and 30 minutes". */
    fun say(seconds: Int): String {
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        val parts = listOfNotNull(
            h.takeIf { it > 0 }?.let { "$it hour${if (it == 1) "" else "s"}" },
            m.takeIf { it > 0 }?.let { "$it minute${if (it == 1) "" else "s"}" },
            s.takeIf { it > 0 }?.let { "$it second${if (it == 1) "" else "s"}" },
        )
        return if (parts.size <= 1) parts.firstOrNull().orEmpty() else parts.dropLast(1).joinToString(", ") + " and " + parts.last()
    }

    /** A clock time as said: [hour] 0 to 23 when [pm] is known or the hour is past 12, else 1 to 12 with [pm] null. */
    data class Time(val hour: Int, val minute: Int, val pm: Boolean?)

    private val CLOCK = Regex("""^(\d{1,2})(?:[:. ](\d{2}))?\s*(a\.?\s?m\.?|p\.?\s?m\.?|o'?clock|in the morning|in the evening|at night|tonight)?$""")
    private val WORD_CLOCK = Regex("""^([a-z]+)(?: ([a-z]+(?:[ -][a-z]+)?))?\s*(a\.?\s?m\.?|p\.?\s?m\.?|o'?clock|in the morning|in the evening|at night)?$""")

    /** "6:30 a.m.", "7", "7 pm", "seven thirty", "noon": the time, or null. */
    fun time(text: String): Time? {
        val day = Regex("""\s+(tomorrow|today)( morning| evening| night)?$""").find(text.lowercase().trim().trimEnd('.', '!', '?'))?.groupValues?.get(2)?.trim()
        val t = text.lowercase().trim().trimEnd('.', '!', '?').replace(Regex("""\s+(tomorrow|today)( morning| evening| night)?$"""), "") +
            when (day) { "morning" -> " in the morning"; "evening" -> " in the evening"; "night" -> " at night"; else -> "" }
        when (t) {
            "noon", "midday", "12 noon" -> return Time(12, 0, true)
            "midnight", "12 midnight" -> return Time(0, 0, false)
        }
        val m = CLOCK.matchEntire(t) ?: WORD_CLOCK.matchEntire(t)?.takeIf { number(it.groupValues[1]) != null } ?: return null
        val hour = number(m.groupValues[1]) ?: return null
        val minute = m.groupValues[2].takeIf { it.isNotEmpty() }?.let { number(it) ?: return null } ?: 0
        if (hour > 23 || minute > 59) return null
        val suffix = m.groupValues[3]
        val pm = when {
            suffix.startsWith("p") || suffix in setOf("in the evening", "at night", "tonight") -> true
            suffix.startsWith("a") || suffix == "in the morning" -> false
            else -> null
        }
        if (pm != null && hour !in 1..12) return null
        if (pm == null && hour > 12) return Time(hour, minute, true)
        return Time(hour, minute, pm)
    }

    /**
     * The 24-hour time [t] means, said at [now]: "7" is whichever of 7:00 and 19:00 comes next, unless
     * [morning] ("wake me up at 7").
     */
    fun resolve(t: Time, now: LocalTime, morning: Boolean = false): LocalTime {
        if (t.pm != null || t.hour == 0 || t.hour > 12) {
            val h = if (t.pm == true) t.hour % 12 + 12 else if (t.pm == false) t.hour % 12 else t.hour
            return LocalTime.of(h, t.minute)
        }
        val am = LocalTime.of(t.hour % 12, t.minute)
        if (morning) return am
        val pm = LocalTime.of(t.hour % 12 + 12, t.minute)
        // Whichever comes first after now, wrapping past midnight.
        fun wait(x: LocalTime) = ((x.toSecondOfDay() - now.toSecondOfDay()) + 86400) % 86400
        return if (wait(am) <= wait(pm)) am else pm
    }
}
