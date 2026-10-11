package dev.argus.bench

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.argus.bench.Metrics.r
import dev.argus.core.audio.Pcm
import dev.argus.core.audio.Wav
import dev.argus.core.llm.Activation
import dev.argus.core.llm.ChatSpec
import dev.argus.core.llm.EngineSpec
import dev.argus.core.llm.LiteRtLmEngine
import dev.argus.core.llm.LlmEngine
import dev.argus.core.llm.Part
import dev.argus.core.speech.MoonshineAsr
import dev.argus.core.speech.SherpaTts
import dev.argus.core.speech.SileroVad
import dev.argus.core.speech.SpeechSynth
import dev.argus.core.speech.SystemTts
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Runs the Milestone 1 suites (research/argus-stack.md §9) for one model and writes a JSON report.
 *
 * Device layout under getExternalFilesDir(null):
 *   models/gemma-4-E2B-it.litertlm, models/gemma-4-E4B-it.litertlm   (adb push)
 *   speech/kokoro-int8-multi-lang-v1_0/ ... silero_vad.onnx           (adb push)
 *   moonshine/<size>/                                                  (downloaded on first run)
 *   clips/ WAV + TXT pairs                                             (recorded in the app, or synthesised)
 *   screens/ PNGs                                                      (captured from SyntheticScreen)
 *   results/<runId>.json
 */
class BenchRunner(
    private val context: Context,
    private val ui: Ui,
    private val args: Map<String, String>,
) {
    interface Ui {
        fun status(text: String)
        /** Renders the synthetic screen and returns a PNG of it. */
        fun captureScreen(id: String, out: File): File
    }

    private val root = checkNotNull(context.getExternalFilesDir(null))
    private val modelKey = args["model"] ?: "e2b"
    private val report = Report(context, File(root, "results"), Report.newRunId(modelKey), args)
    private val today = SimpleDateFormat("EEEE d MMMM yyyy", Locale.US).format(Date())

    private fun modelFile(key: String) = File(root, "models/" + when (key) {
        "e4b" -> "gemma-4-E4B-it.litertlm"
        else -> "gemma-4-E2B-it.litertlm"
    })

    private fun log(text: String) {
        Log.i(TAG, text)
        ui.status(text)
    }

    fun run() {
        val suites = (args["suite"] ?: "all").split(",").map { it.trim() }.toSet()
        fun on(name: String) = "all" in suites || name in suites
        report.note("Run $modelKey suites=$suites on ${Report.deviceInfo(context)}")
        log("Run ${report.runId}: $suites")
        try {
            if (on("cold")) safely("cold") { coldStart() }
            if (on("llm")) safely("llm") { llmSpeed() }
            if (on("screen")) safely("screen") { screenQuestions() }
            if (on("voice")) safely("voice") { voiceTurns() }
            if (on("tools")) safely("tools") { toolCalls() }
            if (on("tamil")) safely("tamil") { tamil() }
            if (on("soak")) safely("soak") { soak((args["soakMinutes"] ?: "20").toDouble()) }
        } finally {
            val file = report.flush()
            log("DONE ${file.absolutePath}")
        }
    }

    private fun safely(suite: String, block: () -> Unit) {
        val t0 = SystemClock.elapsedRealtime()
        try {
            log("== $suite")
            block()
        } catch (t: Throwable) {
            Log.e(TAG, "Suite $suite failed", t)
            report.add(suite, mapOf("error" to (t::class.simpleName + ": " + t.message)))
        } finally {
            log("== $suite finished in ${(SystemClock.elapsedRealtime() - t0) / 1000}s")
        }
    }

    private fun engine(
        key: String = modelKey,
        activation: Activation = Activation.DEFAULT,
        speculative: Boolean? = null,
        cacheDir: File = File(context.cacheDir, "litertlm-$key"),
    ): LlmEngine {
        val file = modelFile(key)
        check(file.exists()) { "Missing model ${file.absolutePath}; push it with adb" }
        return LiteRtLmEngine(
            EngineSpec(
                modelFile = file,
                cacheDir = cacheDir,
                activation = activation,
                speculativeDecoding = speculative,
                maxNumTokens = 4096,
            ),
        )
    }

    private inline fun <T> withEngine(e: LlmEngine, block: (LlmEngine, Double) -> T): T = e.use { block(it, it.load()) }

    // ---- T6: cold start -----------------------------------------------------------------------

    private fun coldStart() {
        val cache = File(context.cacheDir, "litertlm-cold-$modelKey")
        cache.deleteRecursively()
        val cold = engine(cacheDir = cache).use { it.load() }
        val warm = engine(cacheDir = cache).use { it.load() }
        report.add("cold", mapOf("model" to modelKey, "coldInitSec" to r(cold, 2), "cachedInitSec" to r(warm, 2)))
        log("cold init ${"%.1f".format(cold)} s, cached ${"%.1f".format(warm)} s")
    }

    // ---- LLM speed: 1k-token prefill + 256 decode, MTP off/on ----------------------------------

    private fun llmSpeed() {
        for (mtp in listOf(false, true)) {
            withEngine(engine(speculative = mtp)) { e, initSec ->
                // Warm-up turn (first GPU run compiles kernels).
                e.newChat(ChatSpec(maxOutputTokens = 16)).use { it.send(listOf(Part.Text("Say hello."))) }
                repeat(3) { rep ->
                    e.newChat(ChatSpec(maxOutputTokens = 256)).use { chat ->
                        val res = chat.send(listOf(Part.Text(Fixtures.longPrompt)))
                        val s = res.stats
                        report.add(
                            "llm",
                            mapOf(
                                "model" to modelKey, "mtp" to mtp, "rep" to rep, "initSec" to r(initSec, 2),
                                "prefillTokens" to s.prefillTokens, "prefillTokPerSec" to r(s.prefillTokPerSec),
                                "decodeTokens" to s.decodeTokens, "decodeTokPerSec" to r(s.decodeTokPerSec),
                                "engineTtftSec" to r(s.engineTtftSec, 3), "wallTtftMs" to r(s.wallTtftMs),
                                "wallTotalMs" to r(s.wallTotalMs),
                            ),
                        )
                        log("llm mtp=$mtp prefill ${r(s.prefillTokPerSec)} tok/s decode ${r(s.decodeTokPerSec)} tok/s ttft ${r(s.engineTtftSec, 3)} s")
                    }
                }
            }
        }
    }

    // ---- T1: screenshot questions -------------------------------------------------------------

    private fun screenQuestions() {
        val shots = Fixtures.screens.associate { it.id to ui.captureScreen(it.id, File(root, "screens/${it.id}.png")) }
        withEngine(engine()) { e, _ ->
            e.newChat(ChatSpec(maxOutputTokens = 8)).use { it.send(listOf(Part.Text("Hi"))) } // warm-up
            for (screen in Fixtures.screens) {
                for (q in screen.questions) {
                    // Baseline: the question alone, to isolate what the screen costs.
                    val base = ask(e, listOf(Part.Text("Question: ${q.text}")))
                    report.add("screen", row(screen.id, q, "question-only", null, base.first, base.second))
                    val textParts = listOf(Part.Text("On-screen text:\n${screen.screenText}\n\nQuestion: ${q.text}"))
                    val t = ask(e, textParts)
                    report.add("screen", row(screen.id, q, "text", null, t.first, t.second, base.second))
                    for (budget in listOf(280, 560, 1120)) {
                        setVisualBudget(budget)
                        val img = ask(e, listOf(Part.ImageFile(shots.getValue(screen.id)), Part.Text("Question: ${q.text}")))
                        report.add("screen", row(screen.id, q, "image", budget, img.first, img.second, base.second))
                        val both = ask(e, listOf(Part.ImageFile(shots.getValue(screen.id))) + textParts)
                        report.add("screen", row(screen.id, q, "image+text", budget, both.first, both.second, base.second))
                    }
                    setVisualBudget(null)
                }
            }
        }
    }

    @OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)
    private fun setVisualBudget(budget: Int?) {
        com.google.ai.edge.litertlm.ExperimentalFlags.visualTokenBudget = budget
    }

    /** One fresh conversation per question so turns don't share KV state. Returns (answer, stats). */
    private fun ask(e: LlmEngine, parts: List<Part>) =
        e.newChat(ChatSpec(systemPrompt = Fixtures.SCREEN_SYSTEM, maxOutputTokens = 48)).use { chat ->
            val res = chat.send(parts)
            res.text to res.stats
        }

    private fun row(
        screen: String, q: Fixtures.Question, variant: String, budget: Int?,
        answer: String, s: dev.argus.core.llm.TurnStats, baseline: dev.argus.core.llm.TurnStats? = null,
    ): Map<String, Any?> = mapOf(
        "model" to modelKey, "screen" to screen, "question" to q.text, "variant" to variant, "visualBudget" to budget,
        "correct" to Metrics.containsAny(answer, q.expectAny), "answer" to answer.trim(),
        "prefillTokens" to s.prefillTokens, "engineTtftSec" to r(s.engineTtftSec, 3),
        "extraTtftVsQuestionOnlySec" to r(if (baseline?.engineTtftSec != null && s.engineTtftSec != null) s.engineTtftSec!! - baseline.engineTtftSec!! else null, 3),
        "wallTtftMs" to r(s.wallTtftMs), "wallTotalMs" to r(s.wallTotalMs), "decodeTokPerSec" to r(s.decodeTokPerSec),
    ).also { log("screen $screen/$variant${budget?.let { "@$it" } ?: ""} correct=${it["correct"]} ttft=${it["engineTtftSec"]}") }

    // ---- T2: voice turns ----------------------------------------------------------------------

    private fun clips(): List<Pair<Pcm, String>> {
        val dir = File(root, "clips").apply { mkdirs() }
        val recorded = dir.listFiles { f -> f.name.endsWith(".wav") }.orEmpty().sortedBy { it.name }
        if (recorded.isNotEmpty()) {
            report.note("voice: using ${recorded.size} recorded clips from ${dir.absolutePath}")
            return recorded.map { wav ->
                val txt = File(dir, wav.nameWithoutExtension + ".txt")
                Wav.read(wav) to (if (txt.exists()) txt.readText().trim() else "")
            }
        }
        report.note("voice: no recorded clips; synthesising ${Fixtures.voicePrompts.size} clips with Android TTS (WER will be optimistic)")
        val tts = SystemTts(context).apply { load() }
        try {
            return Fixtures.voicePrompts.mapIndexed { i, text ->
                var pcm: Pcm? = null
                tts.synthesize(text) { samples, rate -> pcm = Pcm(samples, rate) }
                val clip = checkNotNull(pcm) { "TTS produced no audio" }
                // Half a second of trailing silence, like a speaker who has just stopped.
                val padded = Pcm(clip.samples + FloatArray(clip.sampleRate / 2), clip.sampleRate)
                Wav.write(File(dir, "synth-$i.wav"), padded)
                padded to text
            }
        } finally {
            tts.close()
        }
    }

    private fun voiceTurns() {
        val clips = clips()
        val vad = SileroVad(File(root, "speech/silero_vad.onnx"))
        val hangoverMs = (args["hangoverMs"] ?: "300").toDouble()

        // ASR: Moonshine Small and Medium (streaming), fed in real time.
        val transcripts = mutableListOf<String>()
        for (size in listOf(MoonshineAsr.Size.SMALL, MoonshineAsr.Size.MEDIUM)) {
            val asr = MoonshineAsr(size, File(root, "moonshine/${size.label}"))
            try {
                asr.ensureModel { log("moonshine ${size.label}: $it") }
                val loadSec = asr.load()
                clips.forEachIndexed { i, (pcm, ref) ->
                    val res = asr.transcribe(pcm)
                    val speechEnd = vad.lastSpeechEnd(pcm)
                    val trailing = speechEnd?.let { pcm.seconds - it }
                    if (size == MoonshineAsr.Size.SMALL) {
                        transcripts += res.text
                        asrFinals[i] = res.finalLatencyMs
                    }
                    report.add(
                        "voice-asr",
                        mapOf(
                            "asr" to size.label, "clip" to i, "audioSec" to r(res.audioSeconds, 2), "loadSec" to r(loadSec, 2),
                            "finalLatencyMs" to r(res.finalLatencyMs), "engineLatencyMs" to res.engineLatencyMs,
                            "trailingSilenceSec" to r(trailing, 2), "wer" to r(if (ref.isNotBlank()) Metrics.wer(ref, res.text) else null, 3),
                            "transcript" to res.text,
                        ),
                    )
                    log("asr ${size.label} clip $i final ${r(res.finalLatencyMs)} ms wer ${if (ref.isNotBlank()) r(Metrics.wer(ref, res.text), 3) else "-"}")
                }
            } finally {
                asr.close()
            }
        }
        vad.close()

        // LLM on each transcript, then every TTS on the first chunk.
        val synths: List<SpeechSynth> = listOf(
            SherpaTts(SherpaTts.Kind.KOKORO, File(root, "speech/kokoro-int8-multi-lang-v1_0"), speakerId = 3),
            SherpaTts(SherpaTts.Kind.SUPERTONIC, File(root, "speech/sherpa-onnx-supertonic-3-tts-int8-2026-05-11")),
            SherpaTts(SherpaTts.Kind.POCKET, File(root, "speech/sherpa-onnx-pocket-tts-int8-2026-01-26")),
            SystemTts(context),
        )
        val loaded = synths.mapNotNull { s ->
            runCatching { s to s.load() }.onFailure { report.add("voice-tts", mapOf("tts" to s.name, "error" to it.toString())) }.getOrNull()
        }
        loaded.forEach { (s, sec) ->
            report.add("voice-tts-load", mapOf("tts" to s.name, "loadSec" to r(sec, 2)) + ((s as? SystemTts)?.engineName?.let { mapOf("engine" to it) } ?: emptyMap()))
            s.synthesize("Warming up.") // first call allocates
        }

        withEngine(engine()) { e, _ ->
            e.newChat(ChatSpec(maxOutputTokens = 8)).use { it.send(listOf(Part.Text("Hi"))) }
            transcripts.forEachIndexed { i, transcript ->
                e.newChat(ChatSpec(systemPrompt = Fixtures.systemPrompt(today), maxOutputTokens = 96)).use { chat ->
                    val t0 = System.nanoTime()
                    var firstChunkMs: Double? = null
                    val sb = StringBuilder()
                    val res = chat.send(listOf(Part.Text(transcript))) { delta ->
                        sb.append(delta)
                        if (firstChunkMs == null && Metrics.words(sb.toString()) >= 4) firstChunkMs = (System.nanoTime() - t0) / 1e6
                    }
                    val reply = res.text.trim()
                    val firstChunk = reply.split(Regex("\\s+")).take(4).joinToString(" ")
                    val firstSentence = reply.split(Regex("(?<=[.!?])\\s")).first()
                    report.add(
                        "voice-llm",
                        mapOf(
                            "model" to modelKey, "clip" to i, "wallTtftMs" to r(res.stats.wallTtftMs),
                            "firstChunkMs" to r(firstChunkMs), "firstSentenceMs" to r(res.stats.wallFirstSentenceMs),
                            "decodeTokPerSec" to r(res.stats.decodeTokPerSec), "prefillTokens" to res.stats.prefillTokens,
                            "reply" to reply,
                        ),
                    )
                    for ((s, _) in loaded) {
                        val chunk = s.synthesize(firstChunk)
                        val sentence = s.synthesize(firstSentence)
                        report.add(
                            "voice-tts",
                            mapOf(
                                "tts" to s.name, "clip" to i,
                                "chunkFirstAudioMs" to r(chunk.firstAudioMs), "chunkRtf" to r(chunk.rtf, 3),
                                "sentenceFirstAudioMs" to r(sentence.firstAudioMs), "sentenceRtf" to r(sentence.rtf, 3),
                                "sentenceAudioSec" to r(sentence.audioSeconds, 2),
                                // Composed estimate: hangover + ASR finalisation + LLM to first chunk + TTS first audio.
                                "composedTurnMsChunk" to r(hangoverMs + asrFinal(i) + (firstChunkMs ?: res.stats.wallTotalMs) + chunk.firstAudioMs),
                                "composedTurnMsSentence" to r(hangoverMs + asrFinal(i) + (res.stats.wallFirstSentenceMs ?: res.stats.wallTotalMs) + sentence.firstAudioMs),
                            ),
                        )
                        log("tts ${s.name} clip $i chunk ${r(chunk.firstAudioMs)} ms sentence ${r(sentence.firstAudioMs)} ms")
                    }
                }
            }
        }
        loaded.forEach { (s, _) -> s.close() }
    }

    private val asrFinals = mutableMapOf<Int, Double>()
    private fun asrFinal(clip: Int): Double = asrFinals[clip] ?: 0.0

    // ---- T3: tool calls -----------------------------------------------------------------------

    private fun toolCalls() {
        withEngine(engine()) { e, _ ->
            for (constrained in listOf(false, true)) {
                var correct = 0
                var malformed = 0
                Fixtures.toolCases.forEachIndexed { i, case ->
                    val chat = e.newChat(
                        ChatSpec(systemPrompt = Fixtures.systemPrompt(today), tools = Fixtures.tools, maxOutputTokens = 64, constrainedToolCalls = constrained),
                    )
                    chat.use {
                        val res = runCatching { it.send(listOf(Part.Text(case.prompt))) }
                        val result = res.getOrNull()
                        val call = result?.toolCalls?.firstOrNull()
                        val toolOk = call?.name == case.expectTool
                        val argsOk = case.expectTool == null || (call != null && runCatching { case.argCheck(call.arguments) }.getOrDefault(false))
                        val ok = res.isSuccess && toolOk && argsOk
                        if (ok) correct++
                        if (res.isFailure || (call != null && call.name !in Fixtures.tools.map { t -> t.name })) malformed++
                        report.add(
                            "tools",
                            mapOf(
                                "model" to modelKey, "constrained" to constrained, "case" to i, "prompt" to case.prompt,
                                "expect" to case.expectTool, "gotTool" to call?.name, "gotArgs" to call?.arguments,
                                "correct" to ok, "error" to res.exceptionOrNull()?.message, "text" to result?.text?.trim(),
                                "wallTtftMs" to r(result?.stats?.wallTtftMs), "wallTotalMs" to r(result?.stats?.wallTotalMs),
                            ),
                        )
                        log("tool c=$constrained #$i expect=${case.expectTool} got=${call?.name} ${if (ok) "OK" else "MISS"}")
                    }
                }
                report.add("tools-summary", mapOf("model" to modelKey, "constrained" to constrained, "correct" to correct, "of" to Fixtures.toolCases.size, "malformed" to malformed))
            }
        }
    }

    // ---- T5: Tamil ----------------------------------------------------------------------------

    private fun tamil() {
        for (act in listOf(Activation.DEFAULT, Activation.FP32)) {
            withEngine(engine(activation = act)) { e, _ ->
                Fixtures.tamilPrompts.forEachIndexed { i, prompt ->
                    e.newChat(ChatSpec(systemPrompt = "நீங்கள் Argus, ஒரு உதவியாளர். தமிழில் சுருக்கமாக பதிலளிக்கவும்.", maxOutputTokens = 96)).use { chat ->
                        val res = chat.send(listOf(Part.Text(prompt)))
                        report.add(
                            "tamil",
                            mapOf(
                                "model" to modelKey, "activation" to act.name, "case" to i, "prompt" to prompt,
                                "reply" to res.text.trim(), "tamilRatio" to r(Metrics.tamilRatio(res.text), 3),
                                "replacementChars" to Metrics.replacementChars(res.text), "decodeTokPerSec" to r(res.stats.decodeTokPerSec),
                            ),
                        )
                        log("tamil $act #$i ratio ${r(Metrics.tamilRatio(res.text), 2)}")
                    }
                }
            }
        }
    }

    // ---- T4: soak -----------------------------------------------------------------------------

    private fun soak(minutes: Double) {
        val tts = SherpaTts(SherpaTts.Kind.KOKORO, File(root, "speech/kokoro-int8-multi-lang-v1_0"), speakerId = 3).apply { load() }
        try {
            withEngine(engine()) { e, _ ->
                val end = SystemClock.elapsedRealtime() + (minutes * 60_000).toLong()
                var turn = 0
                while (SystemClock.elapsedRealtime() < end) {
                    val prompt = Fixtures.voicePrompts[turn % Fixtures.voicePrompts.size]
                    e.newChat(ChatSpec(systemPrompt = Fixtures.systemPrompt(today), maxOutputTokens = 96)).use { chat ->
                        val res = chat.send(listOf(Part.Text(prompt)))
                        val first = res.text.trim().split(Regex("(?<=[.!?])\\s")).first()
                        val ttsStats = tts.synthesize(first)
                        val th = Metrics.thermal(context)
                        report.add(
                            "soak",
                            mapOf(
                                "model" to modelKey, "turn" to turn, "elapsedMin" to r((minutes * 60_000 - (end - SystemClock.elapsedRealtime())) / 60_000.0, 2),
                                "decodeTokPerSec" to r(res.stats.decodeTokPerSec), "engineTtftSec" to r(res.stats.engineTtftSec, 3),
                                "ttsFirstAudioMs" to r(ttsStats.firstAudioMs), "thermalHeadroom10s" to r(th.headroom10s.toDouble(), 3),
                                "thermalStatus" to th.status, "batteryTempC" to th.batteryTempC, "batteryPct" to th.batteryPct,
                            ),
                        )
                        log("soak turn $turn decode ${r(res.stats.decodeTokPerSec)} tok/s headroom ${"%.2f".format(th.headroom10s)} temp ${th.batteryTempC}C")
                    }
                    turn++
                }
            }
        } finally {
            tts.close()
        }
    }
}
