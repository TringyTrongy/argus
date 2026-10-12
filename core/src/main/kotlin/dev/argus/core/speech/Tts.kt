package dev.argus.core.speech

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import dev.argus.core.audio.Pcm
import dev.argus.core.audio.Wav
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Timing of one synthesis call. */
data class TtsStats(
    val firstAudioMs: Double,
    val totalMs: Double,
    val audioSeconds: Double,
    /** False when the engine never reported audio before finishing, so [firstAudioMs] is just the total. */
    val firstAudioObserved: Boolean = true,
) {
    val rtf: Double get() = if (audioSeconds > 0) totalMs / 1000 / audioSeconds else Double.NaN
}

interface SpeechSynth : AutoCloseable {
    val name: String
    /** Returns load seconds. Blocking. */
    fun load(): Double
    /** Synthesises [text]; [onAudio] receives chunks as they are produced. Blocking. */
    fun synthesize(text: String, onAudio: (FloatArray, Int) -> Unit = { _, _ -> }): TtsStats
    /** Ends the synthesis in progress early, e.g. when the user cuts in. Any thread. */
    fun cancel() {}
}

/**
 * The audio callback handed to sherpa-onnx. Its native code calls it through JNI as
 * invoke([F)Ljava/lang/Integer;, a method only a real class has: Kotlin 2 compiles lambdas to
 * synthetic classes that expose just the erased invoke(Object), and the call aborts the process.
 */
private class SampleCallback(private val body: (FloatArray) -> Int) : (FloatArray) -> Int {
    override fun invoke(samples: FloatArray): Int = body(samples)
}

/**
 * sherpa-onnx offline TTS: Kokoro, Pocket TTS or Supertonic, from a model directory.
 * [pocketSteps] is Pocket's flow-matching steps per frame (sherpa's own example uses 2).
 */
class SherpaTts(
    val kind: Kind,
    private val dir: File,
    private val speakerId: Int = 0,
    private val threads: Int = 4,
    val pocketSteps: Int = 2,
    /** Pocket clones this clip's voice, from the model's test_wavs/. */
    private val pocketVoice: String = "bria.wav",
) : SpeechSynth {

    enum class Kind { KOKORO, POCKET, SUPERTONIC }

    override val name = "sherpa-${kind.name.lowercase()}"
    private var tts: OfflineTts? = null
    private var reference: Pcm? = null

    /** Output sample rate once loaded (Kokoro: 24 kHz). */
    val sampleRate: Int get() = checkNotNull(tts) { "TTS not loaded" }.sampleRate()

    override fun load(): Double {
        val t0 = System.nanoTime()
        fun f(name: String) = File(dir, name).absolutePath
        val model = when (kind) {
            Kind.KOKORO -> OfflineTtsModelConfig(
                kokoro = OfflineTtsKokoroModelConfig(
                    model = f("model.int8.onnx"),
                    voices = f("voices.bin"),
                    tokens = f("tokens.txt"),
                    dataDir = f("espeak-ng-data"),
                    lexicon = "${f("lexicon-us-en.txt")},${f("lexicon-zh.txt")}",
                    dictDir = f("dict"),
                ),
                numThreads = threads,
            )
            Kind.POCKET -> OfflineTtsModelConfig(
                pocket = OfflineTtsPocketModelConfig(
                    lmFlow = f("lm_flow.int8.onnx"),
                    lmMain = f("lm_main.int8.onnx"),
                    encoder = f("encoder.onnx"),
                    decoder = f("decoder.int8.onnx"),
                    textConditioner = f("text_conditioner.onnx"),
                    vocabJson = f("vocab.json"),
                    tokenScoresJson = f("token_scores.json"),
                ),
                numThreads = threads,
            )
            Kind.SUPERTONIC -> OfflineTtsModelConfig(
                supertonic = OfflineTtsSupertonicModelConfig(
                    durationPredictor = f("duration_predictor.int8.onnx"),
                    textEncoder = f("text_encoder.int8.onnx"),
                    vectorEstimator = f("vector_estimator.int8.onnx"),
                    vocoder = f("vocoder.int8.onnx"),
                    ttsJson = f("tts.json"),
                    unicodeIndexer = f("unicode_indexer.bin"),
                    voiceStyle = f("voice.bin"),
                ),
                numThreads = threads,
            )
        }
        // Pocket TTS clones a voice from a reference clip shipped with the model. Read it first so a
        // missing file can't leave a native OfflineTts behind.
        if (kind == Kind.POCKET) reference = Wav.read(File(dir, "test_wavs/$pocketVoice"))
        tts = OfflineTts(null, OfflineTtsConfig(model = model))
        return (System.nanoTime() - t0) / 1e9
    }

    @Volatile private var cancelled = false

    override fun cancel() {
        cancelled = true
    }

    // One at a time: the native engine is shared, and a reply cut off by the user may still be in here.
    @Synchronized
    override fun synthesize(text: String, onAudio: (FloatArray, Int) -> Unit): TtsStats {
        val engine = checkNotNull(tts) { "TTS not loaded" }
        cancelled = false
        val rate = engine.sampleRate()
        val t0 = System.nanoTime()
        var first = 0L
        var samples = 0L
        val callback = SampleCallback { chunk ->
            if (first == 0L) first = System.nanoTime()
            samples += chunk.size
            onAudio(chunk, rate)
            if (cancelled) 0 else 1 // 0 stops generation
        }
        val ref = reference
        val audio = if (ref != null) {
            engine.generateWithConfigAndCallback(
                text,
                GenerationConfig(referenceAudio = ref.samples, referenceSampleRate = ref.sampleRate, numSteps = pocketSteps),
                callback,
            )
        } else {
            engine.generateWithCallback(text, speakerId, 1.0f, callback)
        }
        val end = System.nanoTime()
        if (samples == 0L) samples = audio.samples.size.toLong()
        return TtsStats(
            firstAudioMs = ((if (first == 0L) end else first) - t0) / 1e6,
            totalMs = (end - t0) / 1e6,
            audioSeconds = samples.toDouble() / rate,
            firstAudioObserved = first != 0L,
        )
    }

    override fun close() {
        tts?.release()
        tts = null
    }
}

/**
 * Android's built-in TextToSpeech (whatever engine the user has, usually Google Speech Services).
 * Audio is synthesised to a file so the first-audio time comes from [UtteranceProgressListener.onAudioAvailable].
 * With [stream], each chunk is handed to onAudio as it arrives instead of once at the end.
 */
class SystemTts(
    private val context: Context,
    private val locale: Locale = Locale.US,
    private val stream: Boolean = false,
) : SpeechSynth {

    override val name = "android-system"
    private var tts: TextToSpeech? = null
    var engineName: String? = null
        private set

    override fun load(): Double {
        val t0 = System.nanoTime()
        val ready = CountDownLatch(1)
        var status = TextToSpeech.ERROR
        val engine = TextToSpeech(context.applicationContext) { s -> status = s; ready.countDown() }
        check(ready.await(15, TimeUnit.SECONDS) && status == TextToSpeech.SUCCESS) { "System TTS failed to initialise" }
        engine.language = locale
        engineName = engine.defaultEngine
        tts = engine
        return (System.nanoTime() - t0) / 1e9
    }

    /**
     * Picks the best installed voice for [locale]'s language that needs no network, preferring the
     * same country. Returns false when there is none, so the caller can use a bundled voice instead.
     */
    fun useOfflineVoice(): Boolean {
        val engine = tts ?: return false
        val offline = engine.voices.orEmpty().filter { v ->
            v.locale.language == locale.language && !v.isNetworkConnectionRequired &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in v.features.orEmpty()
        }
        val best = offline.sortedWith(
            compareByDescending<android.speech.tts.Voice> { it.locale.country == locale.country }
                .thenByDescending { it.quality }
                .thenBy { it.latency },
        ).firstOrNull() ?: return false
        engine.voice = best
        voiceName = best.name
        return true
    }

    /** Installed English voices that need no network, best first, for the voice picker. */
    fun offlineVoices(): List<android.speech.tts.Voice> {
        val engine = tts ?: return emptyList()
        return engine.voices.orEmpty().filter { v ->
            v.locale.language == locale.language && !v.isNetworkConnectionRequired &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in v.features.orEmpty()
        }.sortedWith(
            compareByDescending<android.speech.tts.Voice> { it.locale.country == locale.country }
                .thenBy { it.locale.country }
                .thenByDescending { it.quality }
                .thenBy { it.name },
        )
    }

    /** Uses the installed voice called [name]; false if there is none. */
    fun useVoice(name: String): Boolean {
        val engine = tts ?: return false
        val v = engine.voices.orEmpty().firstOrNull { it.name == name } ?: return false
        engine.voice = v
        voiceName = v.name
        return true
    }

    /** The voice in use after [useOfflineVoice], for logs and settings. */
    var voiceName: String? = null
        private set

    /** True when the voice for [locale] is installed for offline use. */
    fun isOffline(locale: Locale): Boolean {
        val engine = tts ?: return false
        return engine.voices.orEmpty().any { it.locale.language == locale.language && !it.isNetworkConnectionRequired }
    }

    // One at a time: each call installs its own progress listener on the shared engine.
    @Synchronized
    override fun synthesize(text: String, onAudio: (FloatArray, Int) -> Unit): TtsStats {
        val engine = checkNotNull(tts) { "TTS not loaded" }
        val out = File.createTempFile("argus-tts", ".wav", context.cacheDir)
        val done = CountDownLatch(1)
        var first = 0L
        var bytes = 0L
        var rate = 24000
        var format = android.media.AudioFormat.ENCODING_PCM_16BIT
        val id = "u${System.nanoTime()}"
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onBeginSynthesis(utteranceId: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) {
                rate = sampleRateInHz
                format = audioFormat
            }
            override fun onAudioAvailable(utteranceId: String?, audio: ByteArray) {
                if (first == 0L) first = System.nanoTime()
                bytes += audio.size
                if (stream) onAudio(toFloats(audio, format), rate)
            }
            override fun onDone(utteranceId: String?) = done.countDown()
            override fun onStop(utteranceId: String?, interrupted: Boolean) = done.countDown()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = done.countDown()
            override fun onError(utteranceId: String?, errorCode: Int) = done.countDown()
        })
        val t0 = System.nanoTime()
        val rc = engine.synthesizeToFile(text, Bundle(), out, id)
        if (rc != TextToSpeech.SUCCESS) {
            out.delete()
            error("synthesizeToFile returned $rc")
        }
        if (!done.await(60, TimeUnit.SECONDS)) {
            out.delete()
            error("System TTS timed out")
        }
        val end = System.nanoTime()
        val pcm = if (stream) null else runCatching { Wav.read(out) }.getOrNull()
        out.delete()
        pcm?.let { onAudio(it.samples, it.sampleRate) }
        val bytesPerSample = if (format == android.media.AudioFormat.ENCODING_PCM_FLOAT) 4.0 else 2.0
        val seconds = pcm?.seconds ?: (bytes / bytesPerSample / rate)
        return TtsStats(((if (first == 0L) end else first) - t0) / 1e6, (end - t0) / 1e6, seconds, first != 0L)
    }

    override fun cancel() {
        tts?.stop()
    }

    override fun close() {
        tts?.shutdown()
        tts = null
    }

    private fun toFloats(audio: ByteArray, format: Int): FloatArray {
        val buf = java.nio.ByteBuffer.wrap(audio).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        return if (format == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
            FloatArray(audio.size / 4) { buf.getFloat(it * 4) }
        } else {
            FloatArray(audio.size / 2) { buf.getShort(it * 2) / 32768f }
        }
    }
}
