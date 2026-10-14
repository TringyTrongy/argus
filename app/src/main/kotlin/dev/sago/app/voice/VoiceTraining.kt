package dev.sago.app.voice

import android.util.Log
import dev.sago.core.speech.SileroVad
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * The "Your voice" screen's recorder: the owner reads [SENTENCES] aloud, one clip each, and
 * [VoiceId] makes a voiceprint from them. "Hey Sago" is paused meanwhile so the mic is free.
 */
class VoiceTraining(private val speech: SpeechHost, private val wake: WakeWord, private val voiceId: VoiceId, private val scope: CoroutineScope) {

    sealed interface Step {
        data object Intro : Step
        /** Reading sentence [index]; [heard] once speech has started. */
        data class Reading(val index: Int, val heard: Boolean) : Step
        data object Learning : Step
        /** Trained; [agreement] is how closely the sentences matched (0..1). [test] after a test. */
        data class Trained(val agreement: Float?, val test: Test? = null) : Step
        data class Failed(val reason: String) : Step
    }

    /** A test sentence's result: its similarity to the voiceprint (null if too little was heard), and whether that counts as the owner. */
    data class Test(val listening: Boolean, val similarity: Float? = null, val match: Boolean = false)

    private val _step = MutableStateFlow<Step>(if (voiceId.enrolled.value) Step.Trained(null) else Step.Intro)
    val step: StateFlow<Step> = _step.asStateFlow()

    /** 0..1, the mic's loudness while recording, for the grille. */
    @Volatile var level = 0f
        private set

    @Volatile private var running = false
    private var job: Job? = null

    /** The screen opened: start from where things are. */
    fun open() {
        _step.value = if (voiceId.enrolled.value) Step.Trained(null) else Step.Intro
    }

    fun start() {
        if (job?.isActive == true) return
        if (speech.speaker == null) {
            _step.value = Step.Failed("The voice model isn't on the phone yet.")
            return
        }
        running = true
        wake.hold(true)
        job = scope.launch(Dispatchers.IO) {
            try {
                val clips = ArrayList<FloatArray>()
                for (i in SENTENCES.indices) {
                    if (!running) return@launch
                    _step.value = Step.Reading(i, heard = false)
                    record { _step.value = Step.Reading(i, heard = true) }?.let { clips += it }
                }
                if (!running) return@launch
                _step.value = Step.Learning
                val agreement = voiceId.enroll(clips)
                _step.value = if (agreement != null) Step.Trained(agreement)
                else Step.Failed("Sago couldn't hear enough of your voice. Try again somewhere quieter, a little closer to the phone.")
            } catch (t: Throwable) {
                Log.e(TAG, "Voice training failed", t)
                _step.value = Step.Failed(t.message ?: "The microphone isn't available.")
            } finally {
                running = false
                wake.hold(false)
            }
        }
    }

    /** Skips the sentence being read. */
    fun skip() {
        skipRequested = true
    }

    /** Records one sentence and says how much it sounds like the voiceprint. */
    fun test() {
        if (job?.isActive == true) return
        running = true
        wake.hold(true)
        _step.value = Step.Trained(agreementShown(), Test(listening = true))
        job = scope.launch(Dispatchers.IO) {
            try {
                val clip = record {}
                val sim = clip?.let { voiceId.similarity(it) }
                val match = sim != null && sim >= voiceId.thresholdFor(clip.size)
                Log.i(TAG, "Voice test: ${sim?.let { "%.2f".format(it) } ?: "too little speech"}")
                _step.value = Step.Trained(agreementShown(), Test(listening = false, similarity = sim, match = match))
            } catch (t: Throwable) {
                _step.value = Step.Trained(agreementShown(), Test(listening = false))
            } finally {
                running = false
                wake.hold(false)
            }
        }
    }

    fun forget() {
        cancel()
        voiceId.forget()
        _step.value = Step.Intro
    }

    /** Leaving the screen: stop recording and give the mic back. */
    fun cancel() {
        running = false
        job?.cancel()
        job = null
        if (_step.value is Step.Reading || _step.value is Step.Learning) _step.value = if (voiceId.enrolled.value) Step.Trained(null) else Step.Intro
    }

    private fun agreementShown(): Float? = (_step.value as? Step.Trained)?.agreement

    @Volatile private var skipRequested = false

    /**
     * One clip: the speech frames from the moment the VAD hears the voice until it has been quiet
     * for [END_SILENCE_MS] (or [MAX_MS]); null if nothing was said within [NO_SPEECH_MS].
     */
    private fun record(onHeard: () -> Unit): FloatArray? {
        skipRequested = false
        val frames = LinkedBlockingQueue<FloatArray>(1024)
        val mic = MicCapture { frames.offer(it) }
        val vad = SileroVad(File(speech.dir, "silero_vad.onnx"))
        mic.start()
        try {
            val speechFrames = ArrayList<FloatArray>()
            var heardMs = 0
            var silentMs = 0
            var elapsedMs = 0
            while (running && !skipRequested) {
                val f = frames.poll(200, TimeUnit.MILLISECONDS) ?: continue
                elapsedMs += FRAME_MS
                level = ((dbfs(f) + 60) / 50).toFloat().coerceIn(0f, 1f)
                if (vad.probability(f) > 0.5f) {
                    if (heardMs == 0) onHeard()
                    speechFrames += f
                    heardMs += FRAME_MS
                    silentMs = 0
                } else if (heardMs > 0) {
                    silentMs += FRAME_MS
                }
                if (heardMs >= MIN_SPEECH_MS && silentMs >= END_SILENCE_MS) break
                if (heardMs == 0 && elapsedMs > NO_SPEECH_MS) break
                if (elapsedMs > MAX_MS) break
            }
            level = 0f
            if (skipRequested || heardMs < MIN_SPEECH_MS) return null
            return VoiceId.concat(speechFrames)
        } finally {
            mic.stop()
            vad.close()
        }
    }

    private fun dbfs(frame: FloatArray): Double {
        var sum = 0.0
        for (s in frame) sum += s * s
        return 20 * log10(max(sqrt(sum / frame.size), 1e-6))
    }

    companion object {
        private const val TAG = "Sago"
        private const val FRAME_MS = 32
        private const val MIN_SPEECH_MS = 1000
        private const val END_SILENCE_MS = 900
        private const val NO_SPEECH_MS = 10_000
        private const val MAX_MS = 15_000

        /** Varied sounds, and the way the owner talks to Sago. */
        val SENTENCES = listOf(
            "Hey Sago, what's the weather going to be like tomorrow?",
            "Open YouTube and find me something relaxing to listen to.",
            "The quick brown fox jumps over the lazy dog by the river.",
            "How many grams of sugar are there in one teaspoon?",
            "Tell me the latest news about cricket and technology.",
        )
    }
}
