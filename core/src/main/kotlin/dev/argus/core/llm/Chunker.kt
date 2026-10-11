package dev.argus.core.llm

/**
 * Where to cut streamed model text for speech. The same rules decide both when a chunk is ready
 * and what text goes to the synthesiser, so a measured "first sentence" is exactly what is spoken.
 */
object Chunker {
    /** . ! or ?, optionally closing quotes or brackets, then whitespace. "1.5" and a trailing "." don't count. */
    private val SENTENCE_END = Regex("""[.!?]["')\]”’]*\s""")

    /** The first complete sentence of [text], or null while it is still open. */
    fun firstSentence(text: String): String? {
        val t = text.trimStart()
        val m = SENTENCE_END.find(t) ?: return null
        return t.substring(0, m.range.last).trim()
    }

    /** The first [count] complete words of [text] (each followed by whitespace), or null until then. */
    fun firstWords(text: String, count: Int = 4): String? {
        val m = Regex("""^(\S+\s+){$count}""").find(text.trimStart()) ?: return null
        return m.value.trim()
    }
}
