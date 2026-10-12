package dev.argus.bench

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.argus.bench.Metrics.r
import dev.argus.core.audio.Pcm
import dev.argus.core.audio.Wav
import dev.argus.core.llm.Activation
import dev.argus.core.llm.ChatSpec
import dev.argus.core.llm.Chunker
import dev.argus.core.llm.EngineSpec
import dev.argus.core.llm.LiteRtLmEngine
import dev.argus.core.llm.LlmEngine
import dev.argus.core.llm.Part
import dev.argus.core.llm.TurnStats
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
 *   clips/user-N.wav + user-N.txt                                      (recorded in the app)
 *   clips-synth/                                                       (Android TTS fallback, rewritten each run)
 *   screens/<id>.png, or screens/real-<id>.png to use a real screenshot instead
 *   results/<runId>.json
 *
 * Args (intent extras): suite, model, mtp (off|on|default, for every suite except llm), soakMinutes,
 * hangoverMs, cooldownMaxSec.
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
    private val mtp: Boolean? = when (args["mtp"] ?: "off") {
        "on" -> true
        "default" -> null
        else -> false
    }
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
        val requested = (args["suite"] ?: "all").split(Regex("[,\\s]+")).filter { it.isNotBlank() }.toSet()
        val unknown = requested - SUITES - "all"
        if (unknown.isNotEmpty()) report.note("ERROR unknown suites $unknown; valid: all, ${SUITES.joinToString()}")
        fun on(name: String) = "all" in requested || name in requested
        report.note("Run $modelKey suites=$requested mtp=${mtp ?: "default"} on ${Report.deviceInfo(context)}")
        log("Run ${report.runId}: $requested")
        try {
            if (on("cold")) safely("cold") { coldStart() }
            if (on("llm")) safely("llm") { llmSpeed() }
            if (on("screen")) safely("screen") { screenQuestions() }
            if (on("voice")) safely("voice") { voiceTurns() }
            if (on("tools")) safely("tools") { toolCalls() }
            if (on("tamil")) safely("tamil") { tamil() }
            if (on("soak")) safely("soak", cooldown = false) { soak((args["soakMinutes"] ?: "20").toDouble()) }
        } finally {
            val file = report.flush()
            log("DONE ${file.absolutePath}")
        }
    }

    private fun safely(suite: String, cooldown: Boolean = true, block: () -> Unit) {
        if (cooldown) coolDown(suite)
        val t0 = SystemClock.elapsedRealtime()
        try {
            log("== $suite")
            thermalRow(suite, "start")
            block()
        } catch (t: Throwable) {
            Log.e(TAG, "Suite $suite failed", t)
            report.add(suite, mapOf("error" to t.describe()))
        } finally {
            thermalRow(suite, "end")
            log("== $suite finished in ${(SystemClock.elapsedRealtime() - t0) / 1000}s")
        }
    }

    /** Runs [block] for one case; a failure becomes an error row instead of ending the suite. */
    private inline fun case(suite: String, info: Map<String, Any?>, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.e(TAG, "$suite case $info failed", t)
            report.add(suite, info + ("error" to t.describe()))
        }
    }

    private fun Throwable.describe() = this::class.simpleName + ": " + message

    // ---- Thermal control ----------------------------------------------------------------------

    private fun thermalRow(suite: String, at: String) {
        val th = Metrics.thermal(context)
        report.add(
            "thermal",
            mapOf(
                "forSuite" to suite, "at" to at, "headroom10s" to r(th.headroom10s.toDouble(), 3),
                "status" to th.status, "batteryTempC" to th.batteryTempC, "batteryPct" to th.batteryPct,
            ),
        )
    }

    /** Waits (up to cooldownMaxSec) until the phone is cool enough that the next suite starts unthrottled. */
    private fun coolDown(suite: String) {
        val maxMs = (args["cooldownMaxSec"] ?: "300").toLong() * 1000
        val t0 = SystemClock.elapsedRealtime()
        while (true) {
            val th = Metrics.thermal(context)
            val cool = (th.headroom10s.isNaN() || th.headroom10s < 0.5f) && th.batteryTempC < 35f
            val waited = SystemClock.elapsedRealtime() - t0
            if (cool) return
            if (waited >= maxMs) {
                report.note("$suite started warm after ${waited / 1000}s cooldown: headroom ${th.headroom10s} battery ${th.batteryTempC}C")
                return
            }
            log("cooling before $suite: headroom ${"%.2f".format(th.headroom10s)} battery ${th.batteryTempC}C")
            Thread.sleep(15_000)
        }
    }

    // ---- Engines ------------------------------------------------------------------------------

    private fun engine(
        key: String = modelKey,
        activation: Activation = Activation.DEFAULT,
        speculative: Boolean? = mtp,
        cacheDir: File = File(context.cacheDir, "litertlm-$key"),
        /** Engine-wide cap on visual tokens per image, fixed at init (LiteRT-LM defaults to 280). */
        visualCap: Int? = null,
    ): LlmEngine {
        val file = modelFile(key)
        check(file.exists()) { "Missing model ${file.absolutePath}; push it with adb" }
        return LiteRtLmEngine(
            EngineSpec(
                modelFile = file,
                cacheDir = cacheDir,
                activation = activation,
                speculativeDecoding = speculative,
                visualTokenBudget = visualCap,
                maxNumTokens = 4096,
            ),
        )
    }

    private inline fun <T> withEngine(e: LlmEngine, block: (LlmEngine, Double) -> T): T = e.use { block(it, it.load()) }

    private fun warmUp(e: LlmEngine) = e.newChat(ChatSpec(maxOutputTokens = 8)).use { it.send(listOf(Part.Text("Hi"))) }

    // ---- T6: cold start -----------------------------------------------------------------------

    /**
     * Engine init with an empty cache, then the first text and image turns (the vision encoder loads
     * on the first conversation). bench.ps1 force-stops the app first, so with cold as the first
     * suite, processToReadySec is the time from a fresh process to the first token.
     */
    private fun coldStart() {
        // Captured lazily, after the first text turn, so the capture doesn't count toward processToReadySec.
        val shot by lazy { screenshot(Fixtures.screens.first().id) }
        val cache = File(context.cacheDir, "litertlm-cold-$modelKey")
        for (pass in listOf("empty-cache", "cached")) {
            if (pass == "empty-cache") cache.deleteRecursively()
            engine(cacheDir = cache).use { e ->
                val initSec = e.load()
                val chatStart = System.nanoTime()
                val text = e.newChat(ChatSpec(maxOutputTokens = 16)).use { it.send(listOf(Part.Text("Say hello."))) }
                val textReadySec = (System.nanoTime() - chatStart) / 1e9 - (text.stats.wallTotalMs - text.stats.wallTtftMs) / 1000
                val processToReadySec = (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()) / 1000.0 -
                    (text.stats.wallTotalMs - text.stats.wallTtftMs) / 1000
                val image = e.newChat(ChatSpec(systemPrompt = Fixtures.SCREEN_SYSTEM, maxOutputTokens = 16)).use {
                    it.send(listOf(Part.ImageFile(shot), Part.Text("What is this screen?")))
                }
                report.add(
                    "cold",
                    mapOf(
                        "model" to modelKey, "pass" to pass, "initSec" to r(initSec, 2),
                        "firstTextTtftMs" to r(text.stats.wallTtftMs), "initToFirstTokenSec" to r(initSec + textReadySec, 2),
                        "processToReadySec" to if (pass == "empty-cache") r(processToReadySec, 2) else null,
                        "firstImageTtftMs" to r(image.stats.wallTtftMs),
                    ),
                )
                log("cold $pass init ${"%.1f".format(initSec)} s, first text ${r(text.stats.wallTtftMs)} ms, first image ${r(image.stats.wallTtftMs)} ms")
            }
        }
    }

    // ---- LLM speed: 1k-token prefill + 256 decode, MTP off/on ----------------------------------

    private fun llmSpeed() {
        for (mtpOn in listOf(false, true)) {
            withEngine(engine(speculative = mtpOn)) { e, initSec ->
                // Warm-up turn (first GPU run compiles kernels).
                e.newChat(ChatSpec(maxOutputTokens = 16)).use { it.send(listOf(Part.Text("Say hello."))) }
                repeat(3) { rep ->
                    case("llm", mapOf("mtp" to mtpOn, "rep" to rep)) {
                        e.newChat(ChatSpec(maxOutputTokens = 256)).use { chat ->
                            val s = chat.send(listOf(Part.Text(Fixtures.longPrompt))).stats
                            report.add(
                                "llm",
                                mapOf(
                                    "model" to modelKey, "mtp" to mtpOn, "rep" to rep, "initSec" to r(initSec, 2),
                                    "prefillTokens" to s.prefillTokens, "prefillTokPerSec" to r(s.prefillTokPerSec),
                                    "decodeTokens" to s.decodeTokens, "decodeTokPerSec" to r(s.decodeTokPerSec),
                                    "validDecodeLen" to ((s.decodeTokens ?: 0) >= 200),
                                    "engineTtftSec" to r(s.engineTtftSec, 3), "wallTtftMs" to r(s.wallTtftMs),
                                    "wallTotalMs" to r(s.wallTotalMs),
                                ),
                            )
                            log("llm mtp=$mtpOn prefill ${r(s.prefillTokPerSec)} tok/s decode ${r(s.decodeTokPerSec)} tok/s (${s.decodeTokens} tok) ttft ${r(s.wallTtftMs)} ms")
                        }
                    }
                }
            }
        }
    }

    // ---- T1: screenshot questions -------------------------------------------------------------

    /** A real screenshot at screens/real-<id>.png wins over the rendered synthetic screen. */
    private fun screenshot(id: String): File {
        val real = File(root, "screens/real-$id.png")
        if (real.exists()) return real
        return ui.captureScreen(id, File(root, "screens/$id.png"))
    }

    private fun screenQuestions() {
        val shots = Fixtures.screens.associate { it.id to screenshot(it.id) }
        report.note("screen: sources ${shots.mapValues { it.value.name }}")
        // The litertlm files ship vision signatures only up to 280 tokens per image (engine init refuses
        // more), so the sweep covers the budgets that exist: 70, 140 and 280.
        report.note("screen: visual budgets ${VISUAL_BUDGETS}; this model build caps images at 280 tokens")
        withEngine(engine()) { e, _ ->
            warmUp(e)
            try {
                for (screen in Fixtures.screens) {
                    for (q in screen.questions) {
                        case("screen", mapOf("screen" to screen.id, "question" to q.text)) {
                            setVisualBudget(null)
                            // Baseline: the question alone, to isolate what the screen costs.
                            val base = ask(e, listOf(Part.Text("Question: ${q.text}")))
                            report.add("screen", row(screen.id, q, "question-only", null, base.first, base.second))
                            val textParts = listOf(Part.Text("On-screen text:\n${screen.screenText}\n\nQuestion: ${q.text}"))
                            val t = ask(e, textParts)
                            report.add("screen", row(screen.id, q, "text", null, t.first, t.second, base.second))
                            for (budget in VISUAL_BUDGETS) {
                                setVisualBudget(budget)
                                val img = ask(e, listOf(Part.ImageFile(shots.getValue(screen.id)), Part.Text("Question: ${q.text}")))
                                report.add("screen", row(screen.id, q, "image", budget, img.first, img.second, base.second))
                                val both = ask(e, listOf(Part.ImageFile(shots.getValue(screen.id))) + textParts)
                                report.add("screen", row(screen.id, q, "image+text", budget, both.first, both.second, base.second))
                            }
                        }
                    }
                }
            } finally {
                setVisualBudget(null)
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
        answer: String, s: TurnStats, baseline: TurnStats? = null,
    ): Map<String, Any?> = mapOf(
        "model" to modelKey, "screen" to screen, "question" to q.text, "variant" to variant, "visualBudget" to budget,
        "correct" to Metrics.containsAny(answer, q.expectAny), "answer" to answer.trim(),
        "prefillTokens" to s.prefillTokens, "wallTtftMs" to r(s.wallTtftMs),
        // Wall time includes image decode and the vision encoder; the engine's TTFT does not.
        "extraTtftVsQuestionOnlyMs" to r(baseline?.let { s.wallTtftMs - it.wallTtftMs }),
        "engineTtftSec" to r(s.engineTtftSec, 3), "wallTotalMs" to r(s.wallTotalMs), "decodeTokPerSec" to r(s.decodeTokPerSec),
    ).also { log("screen $screen/$variant${budget?.let { "@$it" } ?: ""} correct=${it["correct"]} ttft=${it["wallTtftMs"]} ms") }

    // ---- T2: voice turns ----------------------------------------------------------------------

    private class Clip(val pcm: Pcm, val reference: String, val name: String)

    private fun clips(): List<Clip> {
        val dir = File(root, "clips").apply { mkdirs() }
        val recorded = dir.listFiles { f -> f.name.startsWith("user-") && f.name.endsWith(".wav") }.orEmpty().sortedBy { it.name }
        if (recorded.isNotEmpty()) {
            report.note("voice: using ${recorded.size} recorded clips from ${dir.absolutePath}")
            return recorded.map { wav ->
                val txt = File(dir, wav.nameWithoutExtension + ".txt")
                Clip(Wav.read(wav), if (txt.exists()) txt.readText().trim() else "", wav.name)
            }
        }
        report.note("voice: no recorded clips; synthesising ${Fixtures.voicePrompts.size} clips with Android TTS (WER will be optimistic)")
        val synthDir = File(root, "clips-synth").apply { deleteRecursively(); mkdirs() }
        return try {
            SystemTts(context).use { tts ->
                tts.load()
                Fixtures.voicePrompts.mapIndexed { i, text ->
                    var pcm: Pcm? = null
                    tts.synthesize(text) { samples, rate -> pcm = Pcm(samples, rate) }
                    val clip = checkNotNull(pcm) { "TTS produced no audio" }
                    // Half a second of trailing silence, like a speaker who has just stopped.
                    val padded = Pcm(clip.samples + FloatArray(clip.sampleRate / 2), clip.sampleRate)
                    Wav.write(File(synthDir, "synth-$i.wav"), padded)
                    Clip(padded, text, "synth-$i")
                }
            }
        } catch (t: Throwable) {
            report.note("ERROR voice: could not synthesise fallback clips (${t.describe()}); record clips in the app")
            emptyList()
        }
    }

    private fun voiceTurns() {
        val clips = clips()
        if (clips.isEmpty()) return
        val hangoverMs = (args["hangoverMs"] ?: "300").toDouble()
        val speechEnds = runCatching { SileroVad(File(root, "speech/silero_vad.onnx")).use { vad -> clips.map { vad.lastSpeechEnd(it.pcm) } } }
            .onFailure { report.note("ERROR voice: Silero VAD unavailable (${it.describe()}); ASR fed whole clips") }
            .getOrElse { clips.map { null } }

        // ASR: Moonshine Small and Medium (streaming), fed in real time up to end of speech + hangover.
        val transcripts = mutableMapOf<Int, String>()
        val asrFinals = mutableMapOf<Int, Double>()
        for (size in listOf(MoonshineAsr.Size.SMALL, MoonshineAsr.Size.MEDIUM)) {
            case("voice-asr", mapOf("asr" to size.label)) {
                MoonshineAsr(size, File(root, "moonshine/${size.label}")).use { asr ->
                    asr.ensureModel { log("moonshine ${size.label}: $it") }
                    val loadSec = asr.load()
                    asr.transcribe(clips.first().pcm, realtime = false) // warm-up: first run allocates
                    clips.forEachIndexed { i, clip ->
                        case("voice-asr", mapOf("asr" to size.label, "clip" to i)) {
                            val speechEnd = speechEnds[i]
                            val feed = speechEnd?.let { it + hangoverMs / 1000 }
                            val res = asr.transcribe(clip.pcm, feedSeconds = feed)
                            val wer = if (clip.reference.isNotBlank()) Metrics.wer(clip.reference, res.text) else null
                            if (size == MoonshineAsr.Size.SMALL) {
                                transcripts[i] = res.text
                                asrFinals[i] = res.finalLatencyMs
                            }
                            report.add(
                                "voice-asr",
                                mapOf(
                                    "asr" to size.label, "clip" to clip.name, "audioSec" to r(clip.pcm.seconds, 2),
                                    "speechEndSec" to r(speechEnd, 2), "fedSec" to r(res.audioSeconds, 2), "loadSec" to r(loadSec, 2),
                                    "finalLatencyMs" to r(res.finalLatencyMs), "stopMs" to r(res.stopMs), "engineLatencyMs" to res.engineLatencyMs,
                                    "endOfSpeechToFinalMs" to r(if (speechEnd != null) hangoverMs + res.finalLatencyMs else null),
                                    "wer" to r(wer, 3), "transcript" to res.text,
                                ),
                            )
                            log("asr ${size.label} ${clip.name} final ${r(res.finalLatencyMs)} ms wer ${wer?.let { r(it, 3) } ?: "-"}")
                        }
                    }
                }
            }
        }
        if (transcripts.isEmpty()) {
            report.note("ERROR voice: no transcripts from Moonshine Small; skipping LLM and TTS")
            return
        }

        // LLM on each transcript, then every TTS on the first chunk and first sentence.
        val synths: List<SpeechSynth> = listOf(
            SherpaTts(SherpaTts.Kind.KOKORO, File(root, "speech/kokoro-int8-multi-lang-v1_0"), speakerId = 3),
            SherpaTts(SherpaTts.Kind.SUPERTONIC, File(root, "speech/sherpa-onnx-supertonic-3-tts-int8-2026-05-11")),
            SherpaTts(SherpaTts.Kind.POCKET, File(root, "speech/sherpa-onnx-pocket-tts-int8-2026-01-26")),
            SystemTts(context),
        )
        try {
            val loaded = synths.filter { s ->
                runCatching {
                    val sec = s.load()
                    s.synthesize("Warming up.") // first call allocates
                    val extra = buildMap {
                        (s as? SystemTts)?.engineName?.let { put("engine", it) }
                        (s as? SherpaTts)?.takeIf { it.kind == SherpaTts.Kind.POCKET }?.let { put("pocketSteps", it.pocketSteps) }
                    }
                    report.add("voice-tts-load", mapOf("tts" to s.name, "loadSec" to r(sec, 2)) + extra)
                }.onFailure { report.add("voice-tts-load", mapOf("tts" to s.name, "error" to it.describe())) }.isSuccess
            }
            withEngine(engine()) { e, _ ->
                warmUp(e)
                for ((i, transcript) in transcripts.toSortedMap()) {
                    case("voice-llm", mapOf("clip" to i)) {
                        e.newChat(ChatSpec(systemPrompt = Fixtures.systemPrompt(today), maxOutputTokens = 96)).use { chat ->
                            val res = chat.send(listOf(Part.Text(transcript)))
                            val reply = res.text.trim()
                            val firstChunk = Chunker.firstWords(reply) ?: reply
                            val firstSentence = Chunker.firstSentence(reply) ?: reply
                            val llmChunkMs = res.stats.wallFirstChunkMs ?: res.stats.wallTotalMs
                            val llmSentenceMs = res.stats.wallFirstSentenceMs ?: res.stats.wallTotalMs
                            report.add(
                                "voice-llm",
                                mapOf(
                                    "model" to modelKey, "clip" to clips[i].name, "wallTtftMs" to r(res.stats.wallTtftMs),
                                    "firstChunkMs" to r(res.stats.wallFirstChunkMs), "firstSentenceMs" to r(res.stats.wallFirstSentenceMs),
                                    "decodeTokPerSec" to r(res.stats.decodeTokPerSec), "prefillTokens" to res.stats.prefillTokens,
                                    "reply" to reply,
                                ),
                            )
                            if (reply.isBlank()) return@use
                            for (s in loaded) {
                                case("voice-tts", mapOf("tts" to s.name, "clip" to clips[i].name)) {
                                    val chunk = s.synthesize(firstChunk)
                                    val sentence = s.synthesize(firstSentence)
                                    val asr = asrFinals[i]
                                    report.add(
                                        "voice-tts",
                                        mapOf(
                                            "tts" to s.name, "clip" to clips[i].name,
                                            "chunkFirstAudioMs" to r(chunk.firstAudioMs), "chunkRtf" to r(chunk.rtf, 3),
                                            "sentenceFirstAudioMs" to r(sentence.firstAudioMs), "sentenceRtf" to r(sentence.rtf, 3),
                                            "sentenceAudioSec" to r(sentence.audioSeconds, 2),
                                            "firstAudioObserved" to (chunk.firstAudioObserved && sentence.firstAudioObserved),
                                            // Sum of separately measured stages (hangover + ASR final + LLM to chunk + TTS first audio).
                                            // A lower bound: no contention between stages. The real end-to-end number comes in M3.
                                            "stageSumMsChunk" to r(asr?.let { hangoverMs + it + llmChunkMs + chunk.firstAudioMs }),
                                            "stageSumMsSentence" to r(asr?.let { hangoverMs + it + llmSentenceMs + sentence.firstAudioMs }),
                                        ),
                                    )
                                    log("tts ${s.name} ${clips[i].name} chunk ${r(chunk.firstAudioMs)} ms sentence ${r(sentence.firstAudioMs)} ms")
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            synths.forEach { runCatching { it.close() } }
        }
    }

    // ---- T3: tool calls -----------------------------------------------------------------------

    private fun toolCalls() {
        withEngine(engine()) { e, _ ->
            warmUp(e)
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
            case("tamil", mapOf("activation" to act.name)) {
                withEngine(engine(activation = act)) { e, _ ->
                    Fixtures.tamilPrompts.forEachIndexed { i, prompt ->
                        case("tamil", mapOf("activation" to act.name, "case" to i)) {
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
        }
    }

    // ---- T4: soak -----------------------------------------------------------------------------

    private fun soak(minutes: Double) {
        SherpaTts(SherpaTts.Kind.KOKORO, File(root, "speech/kokoro-int8-multi-lang-v1_0"), speakerId = 3).use { tts ->
            tts.load()
            withEngine(engine()) { e, _ ->
                val start = SystemClock.elapsedRealtime()
                val end = start + (minutes * 60_000).toLong()
                var turn = 0
                while (SystemClock.elapsedRealtime() < end) {
                    case("soak", mapOf("turn" to turn)) {
                        val prompt = Fixtures.voicePrompts[turn % Fixtures.voicePrompts.size]
                        e.newChat(ChatSpec(systemPrompt = Fixtures.systemPrompt(today), maxOutputTokens = 96)).use { chat ->
                            val res = chat.send(listOf(Part.Text(prompt)))
                            val reply = res.text.trim()
                            val ttsStats = if (reply.isNotBlank()) tts.synthesize(Chunker.firstSentence(reply) ?: reply) else null
                            val th = Metrics.thermal(context)
                            report.add(
                                "soak",
                                mapOf(
                                    "model" to modelKey, "turn" to turn, "elapsedMin" to r((SystemClock.elapsedRealtime() - start) / 60_000.0, 2),
                                    "decodeTokPerSec" to r(res.stats.decodeTokPerSec), "wallTtftMs" to r(res.stats.wallTtftMs),
                                    "ttsFirstAudioMs" to r(ttsStats?.firstAudioMs), "thermalHeadroom10s" to r(th.headroom10s.toDouble(), 3),
                                    "thermalStatus" to th.status, "batteryTempC" to th.batteryTempC, "batteryPct" to th.batteryPct,
                                ),
                            )
                            log("soak turn $turn decode ${r(res.stats.decodeTokPerSec)} tok/s headroom ${"%.2f".format(th.headroom10s)} temp ${th.batteryTempC}C")
                        }
                    }
                    turn++
                }
            }
        }
    }

    private companion object {
        val SUITES = listOf("cold", "llm", "screen", "voice", "tools", "tamil", "soak")
        val VISUAL_BUDGETS = listOf(70, 140, 280)
    }
}
