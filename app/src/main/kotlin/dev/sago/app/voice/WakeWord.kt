package dev.sago.app.voice

import android.content.Context
import android.util.Log
import dev.sago.app.engine.PowerPolicy
import dev.sago.core.speech.MoonshineAsr
import dev.sago.core.speech.SileroVad
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

enum class WakeState { OFF, MISSING_MODEL, PAUSED, LISTENING }

/**
 * What a wake hands the voice loop: the running microphone and its queue (so nothing said after
 * the name is lost), the audio of the window so far, and how loudly the phrase was said. The
 * transcript comes along so nothing is transcribed twice: the [stream] still open mid-sentence, or
 * the finished [text] when the speaker had already paused (with when their speech ended). With
 * neither, the voice loop transcribes [audio] again, unless [final]: Parakeet, the final
 * transcriber, already read it, and will read it again with the rest of the question.
 */
class WakeHandoff(
    val levelDb: Double,
    val mic: MicCapture,
    val frames: LinkedBlockingQueue<FloatArray>,
    val audio: List<FloatArray>,
    val stream: MoonshineAsr.Stream?,
    val text: String?,
    val final: Boolean,
    val speechEndNs: Long,
)

/**
 * "Hey Sago", always on while enabled. The speech recogniser that answers questions also listens
 * for its name: every stretch of speech opens a short window, and [WakePhrase] looks for the
 * greeting and the name in its text. Parakeet transcribes the window once, when the speaker pauses
 * or after 3 s: it spelled the name right where Moonshine wrote "He's a go", and one pass costs less
 * than Moonshine's continuous one. Until Parakeet is loaded (or without it), Moonshine transcribes
 * as the window grows, biased toward "Sago".
 *
 * It replaced a 3.3M-parameter keyword spotter that heard none of the owner's "Hey Argus" attempts
 * in a day of logs, loud and clear ones included. Silero VAD keeps the recogniser off in silence,
 * and windows are capped so long talk (a TV) is transcribed in overlapping pieces, never as one
 * growing line.
 *
 * The microphone is shared: on a wake it passes, still recording, to the voice loop.
 */
class WakeWord(
    private val context: Context,
    private val speech: SpeechHost,
    private val voice: VoiceLoop,
    private val power: PowerPolicy,
    private val voiceId: VoiceId,
    private val scope: CoroutineScope,
    /** Takes the wake; returns false when no voice turn could start (the mic is then closed here). */
    private val onWake: (WakeHandoff) -> Boolean,
) {
    private val _state = MutableStateFlow(WakeState.OFF)
    val state: StateFlow<WakeState> = _state.asStateFlow()

    @Volatile private var enabled = false
    @Volatile private var running = false
    private var worker: Thread? = null
    /**
     * Who owns the running mic: this class until a wake claims it for the voice loop. Guarded by
     * [micLock], never by this object's monitor, which [stop] holds while it waits for the worker.
     */
    private var mic: MicCapture? = null
    private val micLock = Any()

    init {
        // Pause for voice turns and for heat, Battery Saver or a low battery; resume after.
        scope.launch {
            combine(voice.state, power.state, speech.state) { _, _, _ -> }.collect { apply() }
        }
    }

    fun setEnabled(on: Boolean) {
        enabled = on
        apply()
    }

    @Volatile private var held = false

    /** Keeps the mic free while something else records (voice training), then listens again. */
    fun hold(on: Boolean) {
        held = on
        apply()
    }

    @Synchronized
    private fun apply() {
        val s = speech.state.value
        val want = enabled && !held && voice.state.value == VoiceState.IDLE && power.state.value.wakeWordAllowed
        when {
            !enabled -> { stop(); _state.value = WakeState.OFF }
            s is SpeechState.Missing || s is SpeechState.Failed -> { stop(); _state.value = WakeState.MISSING_MODEL }
            !want || s !is SpeechState.Ready -> { stop(); _state.value = WakeState.PAUSED }
            else -> { start(); _state.value = WakeState.LISTENING }
        }
    }

    private fun start() {
        if (running) return
        val frames = LinkedBlockingQueue<FloatArray>(QUEUE)
        val capture = runCatching { MicCapture { frames.offer(it) }.also { it.start() } }
            .onFailure { Log.e(TAG, "Wake word microphone failed", it) }
            .getOrNull() ?: return
        running = true
        synchronized(micLock) { mic = capture }
        worker = Thread({ detect(capture, frames) }, "sago-wake").apply { start() }
    }

    private fun stop() {
        running = false
        worker?.join(500)
        worker = null
        // A wake that claimed the mic first has already taken it to the voice loop.
        synchronized(micLock) { mic?.stop(); mic = null }
    }

    /** One stretch of speech being transcribed: live by Moonshine, or by Parakeet when it ends. */
    private inner class Window(seed: Collection<FloatArray>, val live: Boolean) {
        val audio = ArrayList<FloatArray>(seed)
        /** The window's speech frames alone, for checking whose voice it is. */
        val spoken = ArrayList<FloatArray>()
        @Volatile var text = ""
        /** Partial transcripts in a row that contained the phrase. */
        @Volatile var hits = 0
        val stream: MoonshineAsr.Stream? = if (!live) null else speech.asr.Stream { t ->
            text = t
            hits = if (WakePhrase.heard(t)) hits + 1 else 0
        }
        /** The last second of speech frames' loudness: the phrase, not the talk before it. */
        private val speechDb = ArrayDeque<Double>()
        var asrNs = 0L

        init { push(seed) }

        fun push(frames: Collection<FloatArray>) {
            val s = stream ?: return
            val t0 = System.nanoTime()
            for (f in frames) s.push(f)
            asrNs += System.nanoTime() - t0
        }

        fun add(frame: FloatArray, talking: Boolean, db: Double) {
            audio.add(frame)
            if (talking) {
                spoken.add(frame)
                speechDb.addLast(db)
                if (speechDb.size > LEVEL_FRAMES) speechDb.removeFirst()
            }
            push(listOf(frame))
        }

        val ms: Int get() = audio.size * FRAME_MS

        /** The phrase's loudness: the louder half of its last second of speech, i.e. its vowels. */
        fun level(): Double = speechDb.sortedDescending().take(maxOf(1, speechDb.size / 2)).average().takeIf { !it.isNaN() } ?: -40.0

        /** The window's whole text: Moonshine's, flushed, or Parakeet's single pass. */
        fun finish(): String {
            val t0 = System.nanoTime()
            text = stream?.finish() ?: speech.wakeTranscript(audio).orEmpty()
            asrNs += System.nanoTime() - t0
            return text
        }
    }

    private fun detect(capture: MicCapture, frames: LinkedBlockingQueue<FloatArray>) {
        var vad: SileroVad? = null
        var window: Window? = null
        var handedOff = false
        var failed = false
        // For the log: how much listening cost, so the battery price is measured, not guessed.
        var windows = 0
        var audioMs = 0L
        var asrNs = 0L
        var reportNs = System.nanoTime()
        try {
            // A separate VAD instance: the voice loop's keeps its own state.
            vad = SileroVad(File(speech.dir, "silero_vad.onnx"))
            val recent = ArrayDeque<FloatArray>() // the audio just before speech starts
            var silentMs = 0
            Log.i(TAG, "Wake word listening")
            while (running) {
                val frame = frames.poll(100, TimeUnit.MILLISECONDS) ?: continue
                val p = vad.probability(frame)
                val talking = p > SPEECH_P
                silentMs = if (p < SILENCE_P) silentMs + FRAME_MS else 0
                val w = window
                if (w == null) {
                    recent.addLast(frame)
                    if (!talking) {
                        while (recent.size > PRE_ROLL_FRAMES) recent.removeFirst()
                        continue
                    }
                    // Speech: transcribe from a little before it (the VAD rises a few frames into "Hey").
                    window = Window(recent.toList(), live = !speech.parakeetReady)
                    recent.clear()
                    continue
                }
                w.add(frame, talking, dbfs(frame))
                val ended = silentMs >= END_SILENCE_MS
                val full = w.ms >= WINDOW_MS
                var finished = false
                var heard = when {
                    w.hits >= 2 -> true // seen in two partials in a row: stable, don't wait for a pause
                    ended || full -> { finished = true; w.finish().let { t -> WakePhrase.heard(t) || (ended && WakePhrase.isBareName(t)) } }
                    else -> false
                }
                // "Only my voice": someone else's "Hey Sago" (or the TV's) is a near miss.
                if (heard && !voiceId.isOwner(w.spoken.takeLast(OWNER_FRAMES), "wake")) {
                    Log.i(TAG, "Wake: \"%s\" in someone else's voice; ignored".format(w.text))
                    heard = false
                    if (!finished && !ended && !full) {
                        // Mid-sentence: drop this window; their talk goes on in a fresh one.
                        w.stream?.close()
                        window = null
                        continue
                    }
                }
                if (!heard && !ended && !full) continue
                window = null
                windows++
                audioMs += w.ms
                asrNs += w.asrNs
                if (heard) {
                    // Take the mic for the voice loop, unless a stop() got there first and closed it.
                    val claimed = synchronized(micLock) { (running && mic === capture).also { if (it) mic = null } }
                    if (!claimed) {
                        w.stream?.close()
                        break
                    }
                    running = false
                    handedOff = true
                    // Behind real time by what is still queued: when the speaker actually stopped.
                    val endNs = System.nanoTime() - (silentMs + frames.size * FRAME_MS) * 1_000_000L
                    Log.i(TAG, "Wake: \"%s\" (%d ms of audio, level %.0f dBFS, transcribing took %.0f ms, %s)".format(
                        w.text, w.ms, w.level(), w.asrNs / 1e6, if (ended) "after a pause" else "mid-sentence"))
                    if (finished) w.stream?.close()
                    val handoff = WakeHandoff(
                        w.level(), capture, frames, w.audio.toList(),
                        stream = if (finished) null else w.stream,
                        // A full window was cut mid-sentence: its text is only part of the question.
                        text = if (finished && ended) w.text else null,
                        final = !w.live,
                        speechEndNs = endNs,
                    )
                    scope.launch { if (!onWake(handoff)) rejected(handoff) }
                    break
                }
                if (WakePhrase.nearMiss(w.text)) Log.i(TAG, "Wake: near miss \"%s\" (%d ms)".format(w.text, w.ms))
                w.stream?.close()
                // Long talk goes on in a new window that repeats the last second, so a "Hey Sago"
                // across the cut is still heard whole.
                if (full && !ended) window = Window(w.audio.takeLast(OVERLAP_FRAMES), live = !speech.parakeetReady)
                if (System.nanoTime() - reportNs > REPORT_NS) {
                    Log.i(TAG, "Wake: %d windows, %.0f s of speech transcribed in %.1f s".format(windows, audioMs / 1000.0, asrNs / 1e9))
                    windows = 0; audioMs = 0; asrNs = 0; reportNs = System.nanoTime()
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Wake word stopped", t)
            failed = true
        } finally {
            if (!handedOff) window?.stream?.close()
            vad?.close()
        }
        if (failed) {
            // Give the mic back and try again shortly, rather than show "listening" with nobody listening.
            running = false
            synchronized(micLock) { if (mic === capture) { mic = null; capture.stop() } }
            scope.launch { delay(RETRY_MS); apply() }
        }
    }

    /** The wake found no voice turn to start: close the mic and transcript, and listen again. */
    private fun rejected(handoff: WakeHandoff) {
        Log.w(TAG, "Wake ignored: voice isn't ready")
        handoff.stream?.close()
        handoff.mic.stop()
        apply()
    }

    private fun dbfs(frame: FloatArray): Double {
        var sum = 0.0
        for (x in frame) sum += x * x
        return 10 * kotlin.math.log10(maxOf(sum / frame.size, 1e-12))
    }

    private companion object {
        const val TAG = "Sago"
        const val FRAME_MS = 32
        const val QUEUE = 1024
        const val SPEECH_P = 0.5f
        const val SILENCE_P = 0.35f
        const val PRE_ROLL_FRAMES = 10 // about 320 ms before the VAD fires
        /** A pause this long ends the phrase: transcribe what's left and decide. */
        const val END_SILENCE_MS = 400
        /** "Hey Sago" takes under a second; windows stop here and long talk is cut into pieces. */
        const val WINDOW_MS = 3000
        const val OVERLAP_FRAMES = 31 // about a second
        const val LEVEL_FRAMES = 32 // about a second
        /** The last two seconds or so of speech: the phrase, not whoever spoke before it. */
        const val OWNER_FRAMES = 62
        const val RETRY_MS = 5_000L
        const val REPORT_NS = 10 * 60 * 1_000_000_000L
    }
}
