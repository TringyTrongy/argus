package dev.argus.app.data

import java.util.UUID

enum class Speaker { USER, ARGUS }

enum class TurnStatus {
    /** Argus is still writing this reply. */
    STREAMING,
    DONE,
    /** The user pressed stop. The text so far is kept. */
    STOPPED,
    /** The user spoke over Argus (barge-in, Milestone 3). The text is kept and marked at the cut. */
    INTERRUPTED,
    FAILED,
}

/** What happened inside one reply; shown when the user taps it. */
data class TurnDetails(
    val model: String,
    val firstTokenMs: Double?,
    val firstSentenceMs: Double?,
    val totalMs: Double,
    val decodeTokPerSec: Double?,
    val prefillTokens: Int?,
    val usedInternet: Boolean = false,
    /** Web searches run for this reply. */
    val searches: Int = 0,
    /** Argus wanted to search but couldn't (offline, no key, error); the answer came from memory. */
    val offline: Boolean = false,
    /** Spoken turns: from the end of the user's speech to the final transcript. */
    val heardMs: Double? = null,
    /** Spoken turns: from the end of the user's speech to Argus's first audio. The 3-second target. */
    val spokenMs: Double? = null,
)

data class Turn(
    val id: String = UUID.randomUUID().toString(),
    val speaker: Speaker,
    val text: String,
    val atMillis: Long = System.currentTimeMillis(),
    /** A JPEG in the app's files dir, for turns that carried an image. */
    val imagePath: String? = null,
    val status: TurnStatus = TurnStatus.DONE,
    val details: TurnDetails? = null,
    val error: String? = null,
    /** On-screen text captured with the question (assist overlay); the screenshot is [imagePath]. */
    val screenText: String? = null,
    /** For [TurnStatus.INTERRUPTED]: how much of [text] was spoken before the user cut in. */
    val spokenChars: Int? = null,
)

data class Conversation(
    val id: String = UUID.randomUUID().toString(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val turns: List<Turn> = emptyList(),
) {
    /** The first thing the user said, for the history list. */
    val title: String
        get() = turns.firstOrNull { it.speaker == Speaker.USER }?.text?.lineSequence()?.firstOrNull()?.take(80)
            ?.ifBlank { null } ?: if (turns.any { it.imagePath != null }) "Image" else "New conversation"
}

data class ConversationSummary(val id: String, val title: String, val updatedAt: Long, val turnCount: Int)
