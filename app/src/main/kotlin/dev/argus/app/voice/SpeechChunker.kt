package dev.argus.app.voice

/**
 * Cuts a streamed reply into pieces to speak as soon as each is complete: whole sentences, and for
 * the very first piece also a clause of six or more words, so Argus starts talking sooner.
 * Offsets index into the reply with its leading whitespace dropped, which is how it is stored.
 */
class SpeechChunker(private val emit: (Chunk) -> Unit) {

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
        SENTENCE.find(rest)?.let { return it.range.first + it.value.trimEnd().length }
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
        val MARKDOWN = Regex("""[*_#`>|]+|^\s*[-•]\s+""", RegexOption.MULTILINE)

        /** What the synthesiser should read: no markdown symbols, single spaces. */
        fun clean(s: String) = s.replace(MARKDOWN, " ").replace(WS, " ").trim()
    }
}
