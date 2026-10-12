package dev.argus.core.llm

import com.google.ai.edge.litertlm.ActivationDataType
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import com.google.ai.edge.litertlm.tool
import com.google.gson.Gson
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** [LlmEngine] backed by Google LiteRT-LM (`.litertlm` models, GPU via OpenCL on Adreno). */
@OptIn(ExperimentalApi::class)
class LiteRtLmEngine(override val spec: EngineSpec) : LlmEngine {

    private var engine: Engine? = null

    override fun load(): Double {
        check(engine == null) { "Already loaded" }
        spec.cacheDir.mkdirs()
        // Engine-level experimental flags are read at initialize().
        ExperimentalFlags.enableBenchmark = true
        ExperimentalFlags.enableSpeculativeDecoding = spec.speculativeDecoding
        ExperimentalFlags.visualTokenBudget = spec.visualTokenBudget
        val config = EngineConfig(
            modelPath = spec.modelFile.absolutePath,
            backend = spec.backend.toBackend(),
            visionBackend = spec.visionBackend?.toBackend(),
            audioBackend = spec.audioBackend?.toBackend(),
            maxNumTokens = spec.maxNumTokens,
            cacheDir = spec.cacheDir.absolutePath,
            activationDataType = when (spec.activation) {
                Activation.DEFAULT -> null
                Activation.FP16 -> ActivationDataType.FLOAT16
                Activation.FP32 -> ActivationDataType.FLOAT32
            },
        )
        val e = Engine(config)
        val start = System.nanoTime()
        e.initialize()
        engine = e
        return (System.nanoTime() - start) / 1e9
    }

    override fun newChat(chat: ChatSpec): LlmChat {
        val e = checkNotNull(engine) { "Engine not loaded" }
        // Read when the conversation is created.
        ExperimentalFlags.enableConversationConstrainedDecoding = chat.constrainedToolCalls
        val config = ConversationConfig(
            systemInstruction = chat.systemPrompt?.let { Contents.of(it) },
            initialMessages = chat.history.map { if (it.fromUser) Message.user(it.text) else Message.model(it.text) },
            tools = chat.tools.map { tool(it.toOpenApi()) },
            samplerConfig = SamplerConfig(topK = chat.topK, topP = 1.0, temperature = chat.temperature),
            automaticToolCalling = false,
            maxOutputToken = chat.maxOutputTokens,
            thinkingConfig = ThinkingConfig(enableThinking = chat.thinking),
            prefillPrefaceOnInit = chat.prefillOnCreate,
        )
        return Chat(e.createConversation(config))
    }

    override fun close() {
        engine?.close()
        engine = null
    }

    private fun Accel.toBackend(): Backend = when (this) {
        Accel.CPU -> Backend.CPU()
        Accel.GPU -> Backend.GPU()
        Accel.NPU -> Backend.NPU(nativeLibraryDir = spec.nativeLibraryDir)
    }

    private class Chat(private val conversation: Conversation) : LlmChat {

        private var turns = 0
        @Volatile private var pending: CountDownLatch? = null
        @Volatile private var cancelled = false

        override fun send(parts: List<Part>, onText: (String) -> Unit): TurnResult {
            val contents = Contents.of(parts.map {
                when (it) {
                    is Part.Text -> Content.Text(it.text)
                    is Part.ImageFile -> Content.ImageFile(it.file.absolutePath)
                    is Part.AudioFile -> Content.AudioFile(it.file.absolutePath)
                }
            })
            // Read at send time; the engine thread runs one turn at a time, so this applies to this turn only.
            ExperimentalFlags.visualTokenBudget = parts.filterIsInstance<Part.ImageFile>().firstNotNullOfOrNull { it.visualBudget }
            return run(onText) { cb -> conversation.sendMessageAsync(contents, cb) }
        }

        override fun sendToolResults(results: List<Pair<String, Any?>>, onText: (String) -> Unit): TurnResult {
            val message = Message.tool(Contents.of(results.map { (name, value) -> Content.ToolResponse(name, value) }))
            return run(onText) { cb -> conversation.sendMessageAsync(message, cb) }
        }

        private fun run(onText: (String) -> Unit, start: (MessageCallback) -> Unit): TurnResult {
            val text = StringBuilder()
            val calls = mutableListOf<ToolCall>()
            val done = CountDownLatch(1)
            pending = done
            cancelled = false
            var error: Throwable? = null
            val t0 = System.nanoTime()
            var firstTokenNs = 0L
            var firstChunkNs = 0L
            var firstSentenceNs = 0L
            start(object : MessageCallback {
                override fun onMessage(message: Message) {
                    if (cancelled) return
                    if (firstTokenNs == 0L) firstTokenNs = System.nanoTime()
                    if (message.toolCalls.isNotEmpty()) {
                        // The tool-call block arrives as one message; it is not text to show or speak.
                        message.toolCalls.forEach { calls += ToolCall(it.name, it.arguments) }
                        return
                    }
                    val delta = message.toString()
                    if (delta.isNotEmpty()) {
                        text.append(delta)
                        if (firstChunkNs == 0L && Chunker.firstWords(text.toString()) != null) firstChunkNs = System.nanoTime()
                        if (firstSentenceNs == 0L && Chunker.firstSentence(text.toString()) != null) firstSentenceNs = System.nanoTime()
                        onText(delta)
                    }
                }
                override fun onDone() = done.countDown()
                override fun onError(throwable: Throwable) {
                    error = throwable
                    done.countDown()
                }
            })
            if (!done.await(10, TimeUnit.MINUTES)) {
                conversation.cancelProcess()
                throw IllegalStateException("LLM turn timed out")
            }
            pending = null
            // A cancelled turn returns the text so far; whatever the runtime reports for it is moot.
            if (!cancelled) error?.let { throw it }
            val end = System.nanoTime()
            // After a cancel the runtime still reports the previous turn's numbers.
            val info = if (cancelled) null else runCatching { conversation.getBenchmarkInfo() }.getOrNull()
            val firstTurn = turns++ == 0
            fun ms(ns: Long) = if (ns == 0L) null else (ns - t0) / 1e6
            return TurnResult(
                text = text.toString(),
                toolCalls = calls,
                stats = TurnStats(
                    wallTtftMs = ms(firstTokenNs) ?: (end - t0) / 1e6,
                    wallFirstChunkMs = ms(firstChunkNs),
                    wallFirstSentenceMs = ms(firstSentenceNs),
                    wallTotalMs = (end - t0) / 1e6,
                    // BenchmarkInfo's TTFT always describes the conversation's first turn.
                    engineTtftSec = if (firstTurn) info?.timeToFirstTokenInSecond else null,
                    prefillTokens = info?.lastPrefillTokenCount,
                    decodeTokens = info?.lastDecodeTokenCount,
                    prefillTokPerSec = info?.lastPrefillTokensPerSecond,
                    decodeTokPerSec = info?.lastDecodeTokensPerSecond,
                ),
            )
        }

        /** Stops the turn in flight; [send] returns with the text produced so far. */
        override fun cancel() {
            cancelled = true
            conversation.cancelProcess()
            pending?.countDown()
        }
        override fun tokenCount(): Int = conversation.getTokenCount()
        override fun close() = conversation.close()
    }

    private companion object {
        val gson = Gson()

        fun ToolSpec.toOpenApi(): OpenApiTool {
            val description = mapOf(
                "name" to name,
                "description" to description,
                "parameters" to mapOf(
                    "type" to "object",
                    "properties" to params.associate { p ->
                        p.name to buildMap {
                            put("type", p.type)
                            put("description", p.description)
                            p.enum?.let { put("enum", it) }
                        }
                    },
                    "required" to params.filter { it.required }.map { it.name },
                ),
            )
            val json = gson.toJson(description)
            return object : OpenApiTool {
                override fun getToolDescriptionJsonString(): String = json
                // automaticToolCalling is off: Argus validates and runs tools itself.
                override fun execute(paramsJsonString: String): String = "{}"
            }
        }
    }
}
