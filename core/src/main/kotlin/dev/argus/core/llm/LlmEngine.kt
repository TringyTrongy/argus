package dev.argus.core.llm

import java.io.File

/** Which accelerator a model component runs on. */
enum class Accel { CPU, GPU, NPU }

/** Numeric precision for GPU activations. FP32 is the workaround for non-Latin text corruption on some GPUs. */
enum class Activation { DEFAULT, FP16, FP32 }

data class EngineSpec(
    val modelFile: File,
    val cacheDir: File,
    val backend: Accel = Accel.GPU,
    val visionBackend: Accel? = Accel.GPU,
    val audioBackend: Accel? = null,
    val maxNumTokens: Int = 4096,
    val activation: Activation = Activation.DEFAULT,
    /** MTP speculative decoding; null leaves the runtime default. */
    val speculativeDecoding: Boolean? = null,
    /** Visual tokens per image (Gemma 4: 70/140/280/560/1120); null = model default. */
    val visualTokenBudget: Int? = null,
    /** Native library dir, needed only for NPU. */
    val nativeLibraryDir: String = "",
)

/** A function the model may call. Arguments are flat JSON-schema properties. */
data class ToolSpec(
    val name: String,
    val description: String,
    val params: List<Param> = emptyList(),
) {
    data class Param(val name: String, val type: String, val description: String, val required: Boolean = true, val enum: List<String>? = null)
}

data class ChatSpec(
    val systemPrompt: String? = null,
    val tools: List<ToolSpec> = emptyList(),
    /** Greedy by default: deterministic answers for benchmarking and tool calls. */
    val temperature: Double = 0.0,
    val topK: Int = 1,
    val thinking: Boolean = false,
    val maxOutputTokens: Int? = null,
    /** Grammar-constrain tool-call output (LiteRT-LM experimental flag). */
    val constrainedToolCalls: Boolean = false,
    /** Earlier turns to restore, oldest first (text only), e.g. a saved conversation after a restart. */
    val history: List<HistoryMessage> = emptyList(),
    /** Prefill the system prompt, tools and history when the conversation is created, not on the first send. */
    val prefillOnCreate: Boolean = false,
)

data class HistoryMessage(val fromUser: Boolean, val text: String)

sealed interface Part {
    data class Text(val text: String) : Part
    /** [visualBudget] tokens for this image (70, 140 or 280 in these builds); null = the engine's cap. */
    data class ImageFile(val file: File, val visualBudget: Int? = null) : Part
    data class AudioFile(val file: File) : Part
}

data class ToolCall(val name: String, val arguments: Map<String, Any?>)

/** Engine-reported timings for the last turn, plus wall-clock timings measured around it. */
data class TurnStats(
    val wallTtftMs: Double,
    /** When [Chunker.firstWords] first had 4 complete words. */
    val wallFirstChunkMs: Double?,
    /** When [Chunker.firstSentence] first had a complete sentence. */
    val wallFirstSentenceMs: Double?,
    val wallTotalMs: Double,
    /** LiteRT-LM's derived TTFT (prefill + one decode step). Excludes image preprocessing and the vision encoder; first turn only. */
    val engineTtftSec: Double?,
    val prefillTokens: Int?,
    val decodeTokens: Int?,
    val prefillTokPerSec: Double?,
    val decodeTokPerSec: Double?,
)

data class TurnResult(val text: String, val toolCalls: List<ToolCall>, val stats: TurnStats)

interface LlmEngine : AutoCloseable {
    val spec: EngineSpec
    /** Loads the model; returns init seconds. Call off the main thread. */
    fun load(): Double
    fun newChat(chat: ChatSpec): LlmChat
}

interface LlmChat : AutoCloseable {
    /**
     * Sends one user turn and blocks until the reply is complete. [onText] receives streamed
     * text deltas on the calling thread's executor. Call off the main thread.
     */
    fun send(parts: List<Part>, onText: (String) -> Unit = {}): TurnResult

    /** Sends tool results back after a turn that ended in tool calls. */
    fun sendToolResults(results: List<Pair<String, Any?>>, onText: (String) -> Unit = {}): TurnResult

    fun cancel()
    fun tokenCount(): Int
}
