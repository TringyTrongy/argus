package dev.sago.app.device

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hundreds of things people say, as speech-to-text writes them down, each with what Sago should make
 * of it (`commands-corpus.tsv`: source, what was said, expected, why). The labels are written as
 * [describe] writes a [Command].
 */
class CommandsCorpusTest {

    @Test fun understandsWhatPeopleSay() {
        val rows = javaClass.getResourceAsStream("/commands-corpus.tsv")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split('\t') }
        val wrong = rows.mapNotNull { r ->
            val (said, expected) = r[1] to r[2]
            val got = Commands.parse(said)
            if (same(got, expected)) null else "\"$said\"\n    expected ${norm(expected)}\n    got      ${describe(got)}"
        }
        wrong.forEach(::println)
        println("${rows.size - wrong.size} of ${rows.size} right")
        assertTrue("${wrong.size} of ${rows.size} wrong:\n" + wrong.joinToString("\n"), wrong.isEmpty())
    }

    /**
     * Right if [expected] is what the command comes to on the phone: an app named in passing ("hotels in
     * Paris") may or may not be one, and "go to settings" opens Settings while "go to bed" is a question.
     */
    private fun same(got: Command?, expected: String): Boolean = norm(expected) in readings(got).map(::norm)

    private fun readings(c: Command?): List<String> = when {
        c is Command.SearchIn && !c.sure -> listOf(describe(c.copy(sure = true, otherwise = null)), describe(c.otherwise))
        c is Command.Open && !c.strict -> listOf(describe(c.copy(strict = true)), "null")
        else -> listOf(describe(c))
    }

    private fun norm(s: String): String = s.lowercase()
        .replace(Regex("""[^\p{L}\p{N}();\[\],?=: -]"""), "")
        .replace(Regex("""([(\[;,]) *(the|my) """), "$1 ")
        .replace(Regex("""\s+"""), " ").replace(" ;", ";").replace("( ", "(").replace(" )", ")").trim()

    companion object {
        /** A command the way the corpus writes it: "search_in(youtube; lofi songs)". */
        fun describe(c: Command?): String = when (c) {
            null -> "null"
            is Command.Open -> if (c.strict) "open(${c.name})" else "open?(${c.name})"
            is Command.SearchIn -> if (c.sure) "search_in(${c.app}; ${c.query})" else "search_in?(${c.app}; ${c.query}) or ${describe(c.otherwise)}"
            is Command.SearchHere -> "search_here(${c.query}; ${if (c.sure) "sure" else "unsure"})"
            is Command.Play -> "play(${c.what})"
            is Command.Tap -> if (c.play) "tap_play(${c.target})" else "tap(${c.target})"
            is Command.Type -> "type(${c.text}; submit=${if (c.submit) "yes" else "no"})"
            is Command.Scroll -> "scroll(${c.direction.name.lowercase()})"
            is Command.Nav -> "nav(${c.action.name.lowercase()})"
            is Command.Steps -> c.steps.joinToString(", ", "steps[", "]") { describe(it) }
            is Command.Unclear -> "unclear(${c.text})"
            is Command.Show -> "show(${c.what})"
            is Command.Control -> "control(${if (c.on) "on" else "off"})"
            is Command.Timer -> "timer(${c.seconds}${c.label?.let { "; $it" }.orEmpty()})"
            is Command.Alarm -> "alarm(${c.time.hour}:${"%02d".format(c.time.minute)}${c.label?.let { "; $it" }.orEmpty()})"
            is Command.Torch -> "torch(${if (c.on) "on" else "off"})"
            is Command.Volume -> "volume(${c.percent ?: if (c.up == true) "up" else "down"})"
            is Command.Toggle -> "toggle(${c.radio.name.lowercase()}; ${if (c.on) "on" else "off"})"
            is Command.Switch -> "switch(${c.what}; ${if (c.on) "on" else "off"})"
            is Command.Cannot -> "cannot(${c.what})"
            Command.Battery -> "battery"
        }
    }
}
