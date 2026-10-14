package dev.sago.app.voice

/**
 * Short things said to Sago rather than questions for the model. "Stop" over a reply was too short
 * for a voice check (0.3 s on the phone) and, sent on as a question, would have got an answer.
 */
object Interjections {
    private val I = RegexOption.IGNORE_CASE
    private const val P = """[\s,.!?]*"""

    /** Said over Sago's reply: the user wants it to stop or to wait for them. */
    private val CUT_IN = Regex(
        """^$P((hey|okay|ok|no|oh|sago)$P)*(stop|stop it|stop talking|wait|wait a (sec|second|minute|moment)|hold on|hang on|one (sec|second|moment)|enough|that's enough|cancel|never ?mind|shut up|quiet|be quiet|pause|excuse me|sorry|no no|okay okay|sago)($P(sago|please))?$P$""",
        I,
    )

    /** The whole utterance closes the conversation: nothing to answer, nothing to say back. */
    private val DISMISS = Regex(
        """^$P((okay|ok|alright|no|oh|hey|sago)$P)*(stop|stop it|stop talking|that's enough|enough|cancel|cancel that|never ?mind|forget it|forget about it|shut up|be quiet|quiet|thanks|thank you|that's all|that's it|nothing|no thanks|no thank you|got it|i'm done|done|goodbye|bye)($P(sago|please|then))?$P$""",
        I,
    )

    /** "Wait", "hold on": the user has more to say; keep listening. */
    private val HOLD = Regex("""^$P(wait|wait a (sec|second|minute|moment)|hold on|hang on|one (sec|second|moment)|um+|uh+|hmm+)$P$""", I)

    fun cutsIn(text: String): Boolean = CUT_IN.matches(text.trim())

    fun dismisses(text: String): Boolean = DISMISS.matches(text.trim())

    fun holds(text: String): Boolean = HOLD.matches(text.trim())
}
