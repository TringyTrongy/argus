package dev.sago.app.voice

import android.content.Context
import android.util.Log
import dev.sago.app.net.NetworkTracker
import dev.sago.app.settings.Settings
import dev.sago.core.speech.MoonshineAsr
import dev.sago.core.speech.ParakeetAsr
import dev.sago.core.speech.ParakeetStreamingAsr
import dev.sago.core.speech.SherpaTts
import dev.sago.core.speech.SileroVad
import dev.sago.core.speech.SpeechSynth
import dev.sago.core.speech.SystemTts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

sealed interface SpeechState {
    data object Unloaded : SpeechState
    /** Files that must be pushed to the phone before voice works. */
    data class Missing(val dir: String, val what: List<String>) : SpeechState
    data object Loading : SpeechState
    data object Ready : SpeechState
    data class Failed(val message: String) : SpeechState
}

/** A voice Sago can speak with, for the picker in Settings. */
data class VoiceOption(val id: String, val label: String, val detail: String)

/**
 * Loads and keeps the speech models: Silero VAD, Moonshine Small (streaming ASR) and the voice.
 * The voice is the user's choice from [voices]; by default Android's own TTS when an offline voice
 * is installed (first audio ~50 ms on the OnePlus 15), otherwise the bundled sherpa Pocket voice
 * (~0.3 s). Kokoro measured slower than real time there (research/bench-2026-10-12.md). Model files
 * live under speech/ and are pushed with adb during development.
 */
class SpeechHost(private val context: Context, private val settings: Settings, private val scope: CoroutineScope) {

    private val thread = Executors.newSingleThreadExecutor { Thread(it, "sago-speech-load") }.asCoroutineDispatcher()

    private val _state = MutableStateFlow<SpeechState>(SpeechState.Unloaded)
    val state: StateFlow<SpeechState> = _state.asStateFlow()

    val dir: File get() = File(context.getExternalFilesDir(null), "speech")
    private val vadFile get() = File(dir, "silero_vad.onnx")
    private val pocketDir get() = File(dir, POCKET)
    private val moonshineDir get() = File(dir, "moonshine/${MoonshineAsr.Size.SMALL.label}")

    lateinit var vad: SileroVad
        private set
    lateinit var asr: MoonshineAsr
        private set
    lateinit var tts: SpeechSynth
        private set
    /**
     * Parakeet Unified EN 0.6B for final transcripts, once loaded (after the rest, so voice never
     * waits for it); until then, and without its files, Moonshine's text is final.
     */
    @Volatile private var parakeet: ParakeetAsr? = null
    /** Voiceprints (CAM++), once loaded; null without the model. */
    @Volatile var speaker: dev.sago.core.speech.SpeakerId? = null
        private set
    private val parakeetDir get() = File(dir, PARAKEET)
    /** The voice's output sample rate, learned from its first synthesis. */
    @Volatile var ttsRate = 24000
        private set
    /** How the voice's replies are cut: Android's voices start in ~0.1 s, the bundled ones need a short first piece. */
    val firstWords: Int get() = if (tts is SystemTts) 0 else 5

    /** Which voice is speaking, for logs and settings. */
    @Volatile var voiceLabel: String = ""
        private set

    private val _voices = MutableStateFlow<List<VoiceOption>>(emptyList())
    /** The voices on this phone, filled in once speech has loaded. */
    val voices: StateFlow<List<VoiceOption>> = _voices.asStateFlow()

    private val _voiceId = MutableStateFlow("")
    /** The id of the voice in use. */
    val voiceId: StateFlow<String> = _voiceId.asStateFlow()

    private val _switching = MutableStateFlow<String?>(null)
    /** The voice being loaded or played as a sample, if any. */
    val switching: StateFlow<String?> = _switching.asStateFlow()

    private val _firstAudioMs = MutableStateFlow<Map<String, Double>>(emptyMap())
    /** Measured time to first sound for each voice sampled, by id. */
    val firstAudioMs: StateFlow<Map<String, Double>> = _firstAudioMs.asStateFlow()

    /**
     * Downloads Moonshine (the one speech model that can come straight from its CDN), counted by the
     * network tracker so the lamp shows it. Then loads everything.
     */
    suspend fun downloadAsr(network: NetworkTracker, onProgress: (Float) -> Unit) {
        network.track {
            withContext(Dispatchers.IO) {
                MoonshineAsr(MoonshineAsr.Size.SMALL, moonshineDir).use { it.download(onProgress) }
            }
        }
        _state.value = SpeechState.Unloaded
        ensureLoaded()
    }

    @Synchronized
    fun ensureLoaded() {
        val s = _state.value
        if (s is SpeechState.Ready || s is SpeechState.Loading) return
        val asrCandidate = MoonshineAsr(MoonshineAsr.Size.SMALL, moonshineDir)
        val missing = buildList {
            if (!vadFile.exists()) add("silero_vad.onnx")
            if (!asrCandidate.isModelPresent()) add("moonshine/${MoonshineAsr.Size.SMALL.label}/")
        }
        if (missing.isNotEmpty()) {
            asrCandidate.close()
            _state.value = SpeechState.Missing(dir.absolutePath, missing)
            return
        }
        _state.value = SpeechState.Loading
        scope.launch(thread) {
            try {
                val t0 = System.nanoTime()
                vad = SileroVad(vadFile)
                asrCandidate.load()
                // The wake word is heard by this model too: lean it toward the name, and update the
                // partial text often enough that "Hey Sago" is caught within a few tenths of a second.
                runCatching { asrCandidate.setKeyterms(listOf(WAKE_NAME)) }.onFailure { Log.w(TAG, "Keyterms not supported", it) }
                asrCandidate.updateInterval = ASR_UPDATE_S
                asr = asrCandidate
                val chosen = settings.voice.value.takeIf { it.isNotEmpty() }?.let { id -> runCatching { open(id) }.getOrNull()?.let { id to it } }
                val (id, voice) = chosen ?: autoVoice() ?: run {
                    _state.value = SpeechState.Missing(dir.absolutePath, listOf("$POCKET/ (no offline system voice is installed)"))
                    return@launch
                }
                use(id, voice)
                _voices.value = listVoices()
                Log.i(TAG, "Speech ready in ${"%.1f".format((System.nanoTime() - t0) / 1e9)} s; voice $voiceLabel at $ttsRate Hz")
                _state.value = SpeechState.Ready
                ParakeetAsr(parakeetDir, PARAKEET_THREADS).takeIf { it.isPresent() }?.let { p ->
                    runCatching { p.load() }
                        .onSuccess { s -> parakeet = p; Log.i(TAG, "Parakeet loaded in %.1f s".format(s)) }
                        .onFailure { Log.e(TAG, "Parakeet failed to load; Moonshine's transcripts stay final", it); p.close() }
                }
                // Voiceprints for "only my voice": optional, loaded last.
                dev.sago.core.speech.SpeakerId(java.io.File(dir, SPEAKER_MODEL)).takeIf { it.isPresent() }?.let { s ->
                    runCatching { s.load() }
                        .onSuccess { t -> speaker = s; Log.i(TAG, "Speaker model loaded in %.2f s".format(t)) }
                        .onFailure { Log.e(TAG, "Speaker model failed to load", it); s.close() }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Speech models failed to load", t)
                _state.value = SpeechState.Failed(t.message ?: t::class.simpleName.orEmpty())
            }
        }
    }

    /**
     * Switches to voice [id], remembers it, and says a sample through the same route a reply uses,
     * timing its first sound. Call while Sago isn't talking.
     */
    fun select(id: String) {
        if (_state.value !is SpeechState.Ready || _switching.value != null) return
        _switching.value = id
        settings.setVoice(id)
        scope.launch(thread) {
            try {
                if (id != _voiceId.value) {
                    val old = tts
                    use(id, open(id))
                    // A reply may still be speaking with the old voice; free it once that is surely over.
                    scope.launch { delay(RETIRE_MS); runCatching { old.close() } }
                }
                val ms = sample()
                _firstAudioMs.value = _firstAudioMs.value + (id to ms)
                Log.i(TAG, "Voice $voiceLabel: first sound in %.0f ms".format(ms))
            } catch (t: Throwable) {
                Log.e(TAG, "Could not switch to voice $id", t)
            } finally {
                _switching.value = null
            }
        }
    }

    /**
     * The final transcript of an utterance from Parakeet, or null when it isn't loaded or fails
     * (the caller keeps Moonshine's). Empty when Parakeet heard no words: room noise that Moonshine
     * made into some ("Well, because." on the phone, which Sago then answered). Runs on the caller's
     * thread: the voice thread, after the endpoint, so its time is part of the turn's "heard" latency.
     */
    fun finalTranscript(frames: List<FloatArray>, moonshine: String): String? {
        val p = parakeet ?: return null
        val samples = concat(frames)
        val t0 = System.nanoTime()
        val text = runCatching { p.transcribe(samples) }.onFailure { Log.e(TAG, "Parakeet failed", it) }.getOrNull() ?: return null
        Log.i(TAG, "Transcript: Parakeet %.0f ms for %.1f s: \"%s\" (Moonshine: \"%s\")".format(
            (System.nanoTime() - t0) / 1e6, samples.size / 16000.0, text, moonshine))
        return text.trim()
    }

    /**
     * Development measurement (adb broadcast, debug builds): each recognizer on the same audio,
     * including Parakeet's streaming export fed as a live mic would, to see whether the phone can
     * run it live. The streaming model loads only for this and is freed after.
     */
    fun benchmarkAsr(spoken: List<Pair<String, FloatArray>>) {
        scope.launch(thread) {
            val streaming = ParakeetStreamingAsr(File(dir, PARAKEET_STREAMING), PARAKEET_THREADS)
            try {
                // The sample clip that ships with the model, as a reference, then the user's own words.
                val samples = File(parakeetDir, "test_wavs").listFiles { f -> f.extension == "wav" }.orEmpty().sorted()
                    .map { it.name to dev.sago.core.audio.Wav.read(it).resampled(16000).samples }
                val clips = samples + spoken
                val loadS = if (streaming.isPresent()) streaming.load() else null
                Log.i(TAG, "ASR bench: ${clips.size} clips; Parakeet streaming ${loadS?.let { "loaded in %.1f s".format(it) } ?: "missing"}")
                for ((name, pcm) in clips) {
                    val secs = pcm.size / 16000.0
                    val p = parakeet
                    val off = p?.let { val t0 = System.nanoTime(); it.transcribe(pcm) to (System.nanoTime() - t0) / 1e6 }
                    val live = loadS?.let { streaming.simulate(pcm) }
                    val moon = runCatching { asr.transcribe(dev.sago.core.audio.Pcm(pcm, 16000), realtime = false) }.getOrNull()
                    Log.i(TAG, "ASR bench %s (%.1f s): Parakeet %s | Parakeet live %s | Moonshine %s".format(
                        name, secs,
                        off?.let { "%.0f ms \"%s\"".format(it.second, it.first) } ?: "-",
                        live?.let { "%.0f ms (RTF %.2f) \"%s\"".format(it.second, it.second / 1000 / secs, it.first) } ?: "-",
                        moon?.let { "%.0f ms \"%s\"".format(it.wallSeconds * 1000, it.text) } ?: "-"))
                }
            } catch (t: Throwable) {
                Log.e(TAG, "ASR bench failed", t)
            } finally {
                streaming.close()
            }
        }
    }

    /** Parakeet is loaded, so it can listen for "Hey Sago" too. */
    val parakeetReady: Boolean get() = parakeet != null

    /** A wake-word window's text from Parakeet, or null without it. Wake thread; no log (it hears the room). */
    fun wakeTranscript(frames: List<FloatArray>): String? =
        parakeet?.let { p -> runCatching { p.transcribe(concat(frames)) }.onFailure { Log.e(TAG, "Parakeet failed on a wake window", it) }.getOrNull() }

    private fun concat(frames: List<FloatArray>): FloatArray {
        val out = FloatArray(frames.sumOf { it.size })
        var i = 0
        for (f in frames) { f.copyInto(out, i); i += f.size }
        return out
    }

    /**
     * Wakes Android's TTS engine while the user is still talking. It runs in another process that
     * goes cold when idle: on the OnePlus 15 the first answer after half an hour idle reached the
     * speaker 2.9 s after the user stopped, against 1.1 s when warm. Bundled voices stay warm.
     */
    fun warmUp() {
        val system = (if (_state.value is SpeechState.Ready) tts else null) as? SystemTts ?: return
        scope.launch(thread) { runCatching { system.synthesize("Okay.") } }
    }

    // ---- Voices -----------------------------------------------------------------------------------

    private val locale get() = Locale.getDefault().takeIf { it.language == "en" } ?: Locale.US

    /** Every voice the picker can offer on this phone: Android's offline English voices, then bundled ones. */
    private fun listVoices(): List<VoiceOption> = buildList {
        val system = (tts as? SystemTts) ?: SystemTts(context, locale).takeIf { runCatching { it.load() }.isSuccess }
        system?.offlineVoices()?.forEach { v ->
            // Google's names look like en-in-x-enc-local; the part after "x" tells same-language voices apart.
            val code = v.name.split('-').let { p -> if (p.size > 3 && p[2] == "x") p[3] else v.name }
            add(VoiceOption("$SYSTEM:${v.name}", "Android · ${v.locale.getDisplayName(Locale.ENGLISH)}", "Built into the phone · voice $code"))
        }
        if (system != null && system !== tts) system.close()
        if (File(pocketDir, "lm_main.int8.onnx").exists()) {
            add(VoiceOption("$POCKET_ID:bria.wav", "Pocket · Bria", "Comes with Sago"))
            if (File(pocketDir, "test_wavs/loona.wav").exists()) add(VoiceOption("$POCKET_ID:loona.wav", "Pocket · Loona", "Comes with Sago"))
        }
        if (File(dir, SUPERTONIC).exists()) add(VoiceOption("$SUPERTONIC_ID:0", "Supertonic", "Comes with Sago"))
        if (File(dir, KOKORO).exists()) add(VoiceOption("$KOKORO_ID:3", "Kokoro · Heart", "Comes with Sago · slower than real time on this phone"))
    }

    /** Builds and loads the voice [id]. */
    private fun open(id: String): SpeechSynth {
        val kind = id.substringBefore(':')
        val arg = id.substringAfter(':')
        return when (kind) {
            SYSTEM -> SystemTts(context, locale, stream = true).also { s ->
                s.load()
                check(s.useVoice(arg)) { "Voice $arg is not installed" }
            }
            POCKET_ID -> SherpaTts(SherpaTts.Kind.POCKET, pocketDir, pocketVoice = arg).also { it.load() }
            SUPERTONIC_ID -> SherpaTts(SherpaTts.Kind.SUPERTONIC, File(dir, SUPERTONIC), speakerId = arg.toInt()).also { it.load() }
            KOKORO_ID -> SherpaTts(SherpaTts.Kind.KOKORO, File(dir, KOKORO), speakerId = arg.toInt()).also { it.load() }
            else -> error("Unknown voice $id")
        }
    }

    /** Android's TTS with its best installed offline voice, else bundled Pocket, else null. */
    private fun autoVoice(): Pair<String, SpeechSynth>? {
        val system = SystemTts(context, locale, stream = true)
        if (runCatching { system.load(); system.useOfflineVoice() }.getOrDefault(false)) return "$SYSTEM:${system.voiceName}" to system
        system.close()
        if (!File(pocketDir, "lm_main.int8.onnx").exists()) return null
        return "$POCKET_ID:bria.wav" to SherpaTts(SherpaTts.Kind.POCKET, pocketDir).also { it.load() }
    }

    /** Makes [voice] the one replies use. The first call allocates; pay for it now, and learn the output rate. */
    private fun use(id: String, voice: SpeechSynth) {
        voice.synthesize("Ready.") { _, rate -> ttsRate = rate }
        tts = voice
        _voiceId.value = id
        voiceLabel = when (voice) {
            is SystemTts -> "Android TTS (${voice.voiceName})"
            else -> id.replace(':', ' ').removeSuffix(".wav")
        }
    }

    /** Says a sample with the current voice, as a reply would sound. Returns ms to its first sound. */
    private fun sample(): Double {
        val route = AudioRoute(context)
        route.begin()
        val done = CountDownLatch(1)
        val t0 = System.nanoTime()
        var first = Double.NaN
        try {
            val out = SpeechOut(tts, ttsRate, route.attributes, onFirstAudio = { first = (System.nanoTime() - t0) / 1e6 }, onFinished = { done.countDown() })
            // Chunked like a reply, so the time to first sound is what a reply would get.
            SpeechChunker(firstWords) { out.say(it) }.apply { add(SAMPLE); finish() }
            out.endOfText()
            done.await(20, TimeUnit.SECONDS)
        } finally {
            route.end()
        }
        return first
    }

    companion object {
        const val POCKET = "sherpa-onnx-pocket-tts-int8-2026-01-26"
        const val SUPERTONIC = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11"
        const val KOKORO = "kokoro-int8-multi-lang-v1_0"
        private const val SYSTEM = "system"
        private const val POCKET_ID = "pocket"
        private const val SUPERTONIC_ID = "supertonic"
        private const val KOKORO_ID = "kokoro"
        private const val SAMPLE = "Hi, I'm Sago. I run entirely on your phone, so you can ask me anything, even offline."
        private const val RETIRE_MS = 120_000L
        const val WAKE_NAME = "Sago"
        const val PARAKEET = "parakeet-unified-en-0.6b-int8"
        const val SPEAKER_MODEL = "speaker/wespeaker_en_voxceleb_resnet34_LM.onnx"
        const val PARAKEET_STREAMING = "parakeet-unified-en-0.6b-int8-streaming-1120ms"
        private const val PARAKEET_THREADS = 4
        private const val ASR_UPDATE_S = 0.25
        private const val TAG = "Sago"
    }
}
