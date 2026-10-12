package dev.argus.app.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechChunkerTest {

    private fun chunks(reply: String, step: Int = 3, firstWords: Int = 0): List<SpeechChunker.Chunk> {
        val out = mutableListOf<SpeechChunker.Chunk>()
        val c = SpeechChunker(firstWords) { out += it }
        reply.chunked(step).forEach(c::add)
        c.finish()
        return out
    }

    @Test fun `sentences are spoken as they complete`() {
        val got = chunks("Basmati. Its long grains stay separate when cooked in layers. Sona masoori is softer.")
        assertEquals(listOf("Basmati.", "Its long grains stay separate when cooked in layers.", "Sona masoori is softer."), got.map { it.text })
    }

    @Test fun `offsets index the stored reply`() {
        val reply = "  Six and a half minutes. Then cold water."
        val stored = reply.trimStart()
        chunks(reply).forEach { assertEquals(it.text, stored.substring(it.start, it.end).trim()) }
    }

    @Test fun `decimals and a trailing full stop do not split`() {
        val got = chunks("Use about 1.5 cups of water for every cup of rice")
        assertEquals(listOf("Use about 1.5 cups of water for every cup of rice"), got.map { it.text })
    }

    @Test fun `the first piece may end at a clause once it has six words`() {
        val got = chunks("If you rinse the rice well first, it cooks evenly and stays fluffy. Then rest it.")
        assertEquals("If you rinse the rice well first,", got.first().text)
        assertEquals("it cooks evenly and stays fluffy.", got[1].text)
    }

    @Test fun `a short opening clause waits for the sentence`() {
        val got = chunks("Yes, it will rain after six.")
        assertEquals(listOf("Yes, it will rain after six."), got.map { it.text })
    }

    @Test fun `markdown is not read aloud`() {
        val got = chunks("**Basmati** is better for `biryani`. Done.")
        assertEquals(listOf("Basmati is better for biryani .", "Done."), got.map { it.text })
    }

    @Test fun `a long run-on is cut at a word so speech can start`() {
        val words = (1..40).joinToString(" ") { "word$it" }
        val got = chunks(words, step = 5)
        assert(got.size >= 2) { "expected a cut, got $got" }
        assertEquals(words, got.joinToString(" ") { it.text })
    }

    @Test fun `a slow voice gets a short first piece, then whole sentences`() {
        val got = chunks("A heat pump moves heat from outside to inside. It is efficient.", firstWords = 5)
        assertEquals(listOf("A heat pump moves heat", "from outside to inside.", "It is efficient."), got.map { it.text })
    }

    @Test fun `a short first sentence is not cut for a slow voice`() {
        val got = chunks("Paris, of course. It is the capital.", firstWords = 5)
        assertEquals(listOf("Paris, of course.", "It is the capital."), got.map { it.text })
    }
}
