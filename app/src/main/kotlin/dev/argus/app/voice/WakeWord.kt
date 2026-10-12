package dev.argus.app.voice

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import dev.argus.app.engine.PowerPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

enum class WakeState { OFF, MISSING_MODEL, PAUSED, LISTENING }

/**
 * "Hey Argus", always on while enabled. Silero VAD gates a sherpa-onnx open-vocabulary keyword
 * spotter, so the spotter only runs when someone is talking. A hit starts a voice turn; the voice
 * loop cancels quietly if no question follows (the confirmation stage).
 *
 * A custom-trained first stage (microWakeWord or livekit-wakeword, research §3.4) can replace the
 * spotter behind [detect] later; the spotter then becomes the verifier.
 *
 * The microphone is shared: listening pauses while a voice turn has it.
 */
class WakeWord(
    private val context: Context,
    private val speech: SpeechHost,
    private val voice: VoiceLoop,
    private val power: PowerPolicy,
    private val scope: CoroutineScope,
    /** Gets the wake phrase's loudness (dBFS), so the question that follows can be told from the room. */
    private val onWake: (levelDb: Double) -> Unit,
) {
    private val _state = MutableStateFlow(WakeState.OFF)
    val state: StateFlow<WakeState> = _state.asStateFlow()

    @Volatile private var enabled = false
    private var mic: MicCapture? = null
    private var worker: Thread? = null
    private val frames = LinkedBlockingQueue<FloatArray>(256)
    @Volatile private var running = false

    val dir: File get() = File(speech.dir, "kws")

    init {
        // Pause for voice turns and for heat, Battery Saver or a low battery; resume after.
        scope.launch {
            combine(voice.state, power.state) { v, p -> v to p }.collect { apply() }
        }
    }

    fun setEnabled(on: Boolean) {
        enabled = on
        apply()
    }

    @Synchronized
    private fun apply() {
        val want = enabled && voice.state.value == VoiceState.IDLE && power.state.value.wakeWordAllowed
        when {
            !enabled -> { stop(); _state.value = WakeState.OFF }
            !modelPresent() -> { stop(); _state.value = WakeState.MISSING_MODEL }
            !want -> { stop(); _state.value = WakeState.PAUSED }
            else -> { start(); _state.value = WakeState.LISTENING }
        }
    }

    fun modelPresent(): Boolean = listOf(ENCODER, DECODER, JOINER, TOKENS, KEYWORDS).all { File(dir, it).exists() } &&
        File(speech.dir, "silero_vad.onnx").exists()

    private fun start() {
        if (running) return
        running = true
        frames.clear()
        worker = Thread({ detect() }, "argus-wake").apply { start() }
        mic = runCatching { MicCapture { frames.offer(it) }.also { it.start() } }
            .onFailure { Log.e(TAG, "Wake word microphone failed", it); running = false }
            .getOrNull()
    }

    private fun stop() {
        if (!running) return
        running = false
        mic?.stop()
        mic = null
        worker?.join(300)
        worker = null
    }

    private fun detect() {
        var spotter: KeywordSpotter? = null
        var stream: OnlineStream? = null
        var vad: dev.argus.core.speech.SileroVad? = null
        try {
            spotter = KeywordSpotter(
                null,
                KeywordSpotterConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = File(dir, ENCODER).absolutePath,
                            decoder = File(dir, DECODER).absolutePath,
                            joiner = File(dir, JOINER).absolutePath,
                        ),
                        tokens = File(dir, TOKENS).absolutePath,
                        numThreads = 1,
                    ),
                    keywordsFile = File(dir, KEYWORDS).absolutePath,
                    keywordsThreshold = THRESHOLD,
                ),
            )
            stream = spotter.createStream("")
            // A separate VAD instance: the voice loop's is busy with its own frames.
            vad = dev.argus.core.speech.SileroVad(File(speech.dir, "silero_vad.onnx"))
            var speechTail = 0 // frames to keep feeding the spotter after speech stops
            val preRoll = java.util.ArrayDeque<FloatArray>()
            Log.i(TAG, "Wake word listening")
            // One line per stretch of speech, so a missed "Hey Argus" shows whether it was heard at all.
            var heardFrames = 0
            var peakDb = -120.0
            val recentDb = java.util.ArrayDeque<Double>() // the last second of speech frames
            while (running) {
                val frame = frames.poll(100, TimeUnit.MILLISECONDS) ?: continue
                val talking = vad.probability(frame) > 0.4f
                if (talking) {
                    val db = dbfs(frame)
                    heardFrames++
                    peakDb = maxOf(peakDb, db)
                    recentDb.addLast(db)
                    if (recentDb.size > 32) recentDb.removeFirst()
                } else if (speechTail == 1 && heardFrames > 0) {
                    Log.i(TAG, "Wake word: speech %d ms, peak %.0f dBFS, no match".format(heardFrames * 32, peakDb))
                    heardFrames = 0
                    peakDb = -120.0
                }
                val onset = speechTail == 0 && talking
                speechTail = if (talking) TAIL_FRAMES else maxOf(0, speechTail - 1)
                if (speechTail == 0) {
                    preRoll.addLast(frame)
                    if (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
                    continue
                }
                if (onset) {
                    // The VAD rises a few frames into a word; without the audio before it the spotter
                    // heard "-ey Argus" and missed loud, clear attempts on the phone.
                    spotter.reset(stream)
                    for (f in preRoll) stream.acceptWaveform(f, 16000)
                    preRoll.clear()
                }
                stream.acceptWaveform(frame, 16000)
                while (spotter.isReady(stream)) spotter.decode(stream)
                val hit = spotter.getResult(stream).keyword
                if (hit.isNotBlank()) {
                    // The phrase's level: the louder half of its last second, i.e. its vowels.
                    val level = recentDb.sortedDescending().take(maxOf(1, recentDb.size / 2)).average()
                    Log.i(TAG, "Wake word: $hit (speech %d ms, peak %.0f dBFS, level %.0f dBFS)".format(heardFrames * 32, peakDb, level))
                    spotter.reset(stream)
                    running = false
                    // Hand the microphone to the voice loop.
                    scope.launch { mic?.stop(); mic = null; onWake(level) }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Wake word stopped", t)
        } finally {
            stream?.release()
            spotter?.release()
            vad?.close()
        }
    }

    private fun dbfs(frame: FloatArray): Double {
        var sum = 0.0
        for (x in frame) sum += x * x
        return 10 * kotlin.math.log10(maxOf(sum / frame.size, 1e-12))
    }

    private companion object {
        const val TAG = "Argus"
        const val ENCODER = "encoder.onnx"
        const val DECODER = "decoder.onnx"
        const val JOINER = "joiner.onnx"
        const val TOKENS = "tokens.txt"
        /** "Hey Argus" tokenised for the spotter's BPE units (scripts/fetch-wake-model.ps1 writes it). */
        const val KEYWORDS = "keywords.txt"
        const val THRESHOLD = 0.25f
        const val TAIL_FRAMES = 20 // about 640 ms
        const val PRE_ROLL_FRAMES = 10 // about 320 ms before the VAD fires
    }
}
