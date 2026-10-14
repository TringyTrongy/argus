package dev.sago.app.voice

import dev.sago.app.chat.Formulas

/**
 * Cuts a streamed reply into pieces to speak as soon as each is complete: whole sentences, and for
 * the very first piece also a clause of six or more words, so Sago starts talking sooner.
 * Offsets index into the reply with its leading whitespace dropped, which is how it is stored.
 */
class SpeechChunker(
    /**
     * For voices that take a while per piece (the bundled sherpa ones), cut the very first piece
     * after this many words even mid-sentence, so the first sound comes sooner; 0 = only at
     * punctuation. On the phone Pocket needed ~1.6 s for a whole first sentence.
     */
    private val firstWords: Int = 0,
    private val emit: (Chunk) -> Unit,
) {

    data class Chunk(val text: String, val start: Int, val end: Int)

    private val buf = StringBuilder()
    private var emitted = 0
    private var first = true

    @Synchronized
    fun add(delta: String) {
        if (buf.isEmpty()) buf.append(delta.trimStart()) else buf.append(delta)
        while (true) {
            val rest = buf.substring(emitted)
            val cut = boundary(rest) ?: break
            push(rest.substring(0, cut), emitted, emitted + cut)
            // Skip the whitespace after the boundary.
            var next = emitted + cut
            while (next < buf.length && buf[next].isWhitespace()) next++
            emitted = next
        }
    }

    /** The reply is complete: speak whatever is left. */
    @Synchronized
    fun finish() {
        if (emitted < buf.length) push(buf.substring(emitted), emitted, buf.length)
        emitted = buf.length
    }

    private fun boundary(rest: String): Int? {
        val sentence = SENTENCE.find(rest)?.let { it.range.first + it.value.trimEnd().length }
        if (first && firstWords > 0) {
            // The end of the firstWords-th word, once the word after it has started (so it is complete).
            val ends = WORD.findAll(rest).map { it.range.last + 1 }.toList()
            val cut = if (ends.size > firstWords) ends[firstWords - 1] else null
            if (cut != null && (sentence == null || cut < sentence)) return cut
        }
        sentence?.let { return it }
        if (first) {
            CLAUSE.findAll(rest).firstOrNull { words(rest.substring(0, it.range.first)) >= 6 }?.let { return it.range.first + 1 }
        }
        // A run-on with no punctuation: cut at a word boundary so speech can start.
        if (words(rest) > 28) return rest.trimEnd().lastIndexOf(' ').takeIf { it > 0 }
        return null
    }

    private fun push(raw: String, start: Int, end: Int) {
        val text = clean(raw)
        first = false
        if (text.isNotBlank()) emit(Chunk(text, start, end))
    }

    private fun words(s: String) = s.split(WS).count { it.isNotBlank() }

    private companion object {
        val SENTENCE = Regex("""[.!?]["')\]”’]*\s""")
        val CLAUSE = Regex("""[,;:]\s""")
        val WS = Regex("""\s+""")
        val WORD = Regex("""\S+""")
        val MARKDOWN = Regex("""[*_#`>|]+|^\s*[-•]\s+""", RegexOption.MULTILINE)

        /**
         * What the synthesiser should read: formulas spelt out ("N O 2", not "dollar backslash text"),
         * then no markdown symbols, single spaces. Formulas first: markdown removal eats LaTeX's "_".
         */
        fun clean(s: String) = Formulas.forSpeech(s).replace(MARKDOWN, " ").replace(WS, " ").trim()
    }
}
