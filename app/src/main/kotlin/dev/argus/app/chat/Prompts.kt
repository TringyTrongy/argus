package dev.argus.app.chat

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Prompts {
    /** Gemma 4's training data ends around here; the model is told so it can flag stale facts. */
    const val KNOWLEDGE_CUTOFF = "January 2025"

    fun system(now: Date = Date()): String {
        val today = SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.US).format(now)
        return """
            You are Argus, a voice assistant that runs entirely on the user's phone.
            It is $today. Your knowledge ends around $KNOWLEDGE_CUTOFF; if a question depends on newer facts, say so.
            Answer first, in one or two short sentences. No filler, no preamble, no follow-up offers.
            Your replies are spoken aloud: no markdown, no bullet points, no emoji, no URLs; write numbers and units the way you'd say them.
            When the user shares an image or a screenshot, answer about what is in it.
            If the user asks for more detail, give it.
        """.trimIndent()
    }
}
