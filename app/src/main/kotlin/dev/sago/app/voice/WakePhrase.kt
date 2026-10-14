package dev.sago.app.voice

/**
 * "Hey Sago" in a transcript, however Moonshine spells it. The name must follow a greeting
 * ("hey", "hi", "okay"…): a bare "Sago" or "so go" starts too many ordinary sentences.
 * The name may come out as "Sago", "Saga", "Sego", "Saygo" or split ("say go"): one letter off
 * the name, alone or as two words joined, counts. "So go" doesn't: "okay, so go ahead" is everyday talk.
 *
 * On the phone Moonshine also ran the two words together or re-cut them: "Isago.", "He's a go.".
 * So the letters of a few neighbouring words, joined, may also spell a greeting and then exactly
 * "sago", provided both ends fall on word boundaries ("he's a good idea" doesn't count).
 */
object WakePhrase {
    private val GREETINGS = setOf("hey", "hi", "hay", "hei", "ok", "okay", "hello", "hallo", "yo")
    /**
     * How Moonshine sometimes hears "Hey" ("A. August." for "Hey Argus"; Parakeet wrote "Here, Sago."
     * for the owner on the phone). "A saga" and "a sago pudding" are ordinary English, so these count
     * only first in the transcript and with the exact name.
     */
    private val WEAK_GREETINGS = setOf("a", "eh", "heh", "here", "que")
    /** How Moonshine splits the name in two: "say go", "sa go", "se go". */
    private val SPLIT_FIRST = setOf("sa", "say", "se")
    private const val NAME = "sago"
    /** Greetings as they come out when run into the name: "He's a go", "Heysago". */
    private val JOINED = listOf("hey", "hay", "hei", "hes", "he", "hi", "okay", "ok")
    /** The same from a weak "Hey" ("Isago."): only as the transcript's first word, as for [WEAK_GREETINGS]. */
    private val JOINED_WEAK = listOf("i", "a", "eh", "e")
    /** Likely mishearings more than one letter from the name; extend these from the phone's wake logs. */
    private val HEARD_AS = setOf("sega", "segoe", "sargo")
    private val WORD = Regex("[A-Za-z']+")
    /** How far into a transcript a wake phrase is still taken as an address, not a mention. */
    private const val LEAD_WORDS = 6

    private data class Word(val text: String, val end: Int)

    private fun words(text: String) = WORD.findAll(text).map { Word(it.value.lowercase().replace("'", ""), it.range.last + 1) }.toList()

    /** True for a word that is the name as Moonshine hears it. */
    fun isName(word: String): Boolean = word in HEARD_AS || (word.length in 3..6 && distance(word, NAME) <= 1)

    /**
     * Where the wake phrase ends in [text] (a character index), or -1. Looks at the first [within]
     * words, so "what does hey sago mean" is a mention, not an address.
     */
    fun end(text: String, within: Int = Int.MAX_VALUE): Int {
        val w = words(text)
        for (i in 0 until minOf(w.size - 1, within)) {
            val strong = w[i].text in GREETINGS
            if (!strong && (i != 0 || w[i].text !in WEAK_GREETINGS)) continue
            val one = w[i + 1].text
            // Only the name's own split ("say go"): "Hey Sam, go get your shoes" is not "Hey Samgo".
            val two = if (i + 2 < w.size && one in SPLIT_FIRST && w[i + 2].text == "go") one + w[i + 2].text else null
            if (if (strong) isName(one) else one == NAME) return w[i + 1].end
            if (two != null && (if (strong) isName(two) else two == NAME)) return w[i + 2].end
        }
        for (i in 0 until minOf(w.size, within)) {
            var joined = ""
            for (j in i until minOf(w.size, i + 4)) {
                joined += w[j].text
                if (JOINED.any { joined == it + NAME } || (i == 0 && JOINED_WEAK.any { joined == it + NAME })) return w[j].end
            }
        }
        return -1
    }

    /**
     * Parakeet's spellings that trip up what reads the question: "to morrow" (a weather lookup for a
     * place called "Chennai to morrow"), "What's$100" with the amount glued on.
     */
    fun tidy(text: String): String = text
        .replace(Regex("""\bto (morrow|day|night)\b""", RegexOption.IGNORE_CASE)) { "to" + it.groupValues[1] }
        .replace(Regex("""(?<=[A-Za-z'])(?=[$₹€£]\d)"""), " ")

    /** True when [text] contains the wake phrase. */
    fun heard(text: String): Boolean = end(text) >= 0

    /**
     * Nothing but the name, exactly ("Sago."): Parakeet dropped the owner's "Hey" on the phone. Said on
     * its own after a pause it is an address; inside a sentence it is a mention, so the caller checks the pause.
     */
    fun isBareName(text: String): Boolean = words(text).singleOrNull()?.text == NAME

    /**
     * The question after a leading "Hey Sago" (and anything said before it); [text] unchanged
     * without one. A phrase further in than [within] words is a mention, unless the caller knows
     * this utterance began with a wake (then the room talk before it goes too).
     */
    fun strip(text: String, within: Int = LEAD_WORDS): String {
        val at = end(text, within)
        return if (at < 0) text.trim() else text.substring(at).trimStart(' ', ',', '.', '!', '?', ';', ':', '-').trim()
    }

    /**
     * For a transcript known to start with the wake phrase but spelt by a model without the name
     * bias (Parakeet: "Hey Sego," "Hi Saygo."): drops a leading greeting and the "s" word after it.
     */
    fun stripLoose(text: String): String {
        val w = words(text)
        if (w.size < 2 || (w[0].text !in GREETINGS && w[0].text !in WEAK_GREETINGS) || w[1].text.firstOrNull() !in setOf('s', 'z', 'c')) return text.trim()
        return text.substring(w[1].end).trimStart(' ', ',', '.', '!', '?', ';', ':', '-').trim()
    }

    /** Only greetings and the name, e.g. "Sago." or "Hey." caught on its own after a wake: not a question. */
    fun isOnlyWake(text: String): Boolean {
        val w = words(text)
        return w.isNotEmpty() && w.all { it.text in GREETINGS || it.text in WEAK_GREETINGS || isName(it.text) }
    }

    /**
     * Close enough to the phrase to be worth logging while tuning: an "s" word of four or more
     * letters near the name ("Sego", "Sagar"), alone or after a greeting. Ordinary talk ("not all
     * the same", "a page", "it was a good") is never logged.
     */
    fun nearMiss(text: String): Boolean {
        val w = words(text).take(LEAD_WORDS)
        fun close(s: String, d: Int) = s.length >= 4 && s[0] == 's' && distance(s, NAME) <= d
        return w.any { it.text in HEARD_AS || close(it.text, 1) } ||
            w.zipWithNext().any { (a, b) -> a.text in GREETINGS && close(b.text, 2) }
    }

    private fun distance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return prev[b.length]
    }
}
