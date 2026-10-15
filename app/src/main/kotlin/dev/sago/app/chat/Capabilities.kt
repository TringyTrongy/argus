package dev.sago.app.chat

import dev.sago.app.device.Commands

/**
 * "What can you do?" answered from what Sago really does, with no model: the model knows nothing of
 * the phone controls, which are rules that never reach it.
 */
object Capabilities {
    private val ASKS = Regex(
        """^(what can you do|what else can you do|what are you able to do|what can i ask you|what should i ask you|what do you do|help|help me|how can you help( me)?|what are your (features|abilities|capabilities|skills)|what things can you do)$""",
        RegexOption.IGNORE_CASE,
    )

    fun answer(question: String, screenControl: Boolean): String? {
        if (!ASKS.matches(Commands.core(question).trimEnd('.', '?', '!'))) return null
        val screen = if (screenControl) "read your screen and tap, type or scroll there, " else ""
        return "I answer questions, and look up fresh things like weather, news and prices. " +
            "On your phone I can open apps and search in them, ${screen}play videos, set timers, alarms and reminders, and switch the flashlight, volume, Wi-Fi and Bluetooth. " +
            "Say \"${Commands.KEYWORD}\" for command mode: I keep listening without \"Hey Sago\" and do what you say on the phone until you say done." +
            if (screenControl) "" else " Turn on screen control in my settings and I can tap and scroll for you too."
    }
}
