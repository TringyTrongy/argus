package dev.argus.app.voice

import android.content.Context
import android.util.Log
import dev.argus.app.chat.Assistant
import dev.argus.app.chat.ScreenContext
import dev.argus.app.engine.ArgusService
import dev.argus.app.engine.EngineHost
import dev.argus.app.engine.EngineState
import dev.argus.core.speech.MoonshineAsr
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

enum class VoiceState { IDLE, LISTENING, THINKING, SPEAKING }

sealed interface VoiceEvent {
    /** Listening ended without any speech. */
    data object NotHeard : VoiceEvent
    data class Failed(val message: String) : VoiceEvent
}

/**
 * One push-to-talk turn: listen until the speaker stops, transcribe, answer, and speak the answer
 * sentence by sentence while it is still being written. The microphone stays open while Argus
 * talks; if the user speaks over it (barge-in), Argus stops, marks the answer at the cut, and
 * listens again.
 *
 * Threads: the mic thread only enqueues frames; one voice thread runs VAD, ASR and endpointing;
 * the LLM and TTS run on their own threads and report back through callbacks.
 */
class VoiceLoop(
    private val context: Context,
    private val speech: SpeechHost,
    private val engine: EngineHost,
    private val assistant: Assistant,
) {
    private val _state = MutableStateFlow(VoiceState.IDLE)
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private val _partial = MutableStateFlow("")
    /** The live transcript while listening. */
    val partial: StateFlow<String> = _partial.asStateFlow()

    private val _events = MutableSharedFlow<VoiceEvent>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<VoiceEvent> = _events.asSharedFlow()

    /** Set by the assist overlay: the screen the user is asking about. */
    @Volatile var screenContext: (() -> ScreenContext?)? = null

    /** Silence after speech that ends the turn. */
    @Volatile var hangoverMs = 400

    @Volatile private var micLevel = 0f
    private val route = AudioRoute(context)
    private val frames = LinkedBlockingQueue<FloatArray>(1024)
    private var mic: MicCapture? = null
    private var worker: Thread? = null
    @Volatile private var out: SpeechOut? = null
    @Volatile private var sessionOpen = false
    /** Bumped per session so a previous session's voice thread can't touch this one. */
    @Volatile private var session = 0
    @Volatile private var endRequested = false

    // Voice-thread state.
    private var stream: MoonshineAsr.Stream? = null
    private val preRoll = ArrayDeque<FloatArray>()
    private var listenStartNs = 0L
    private var heardSpeech = false
    private var speechRun = 0
    private var silenceMs = 0
    private var floorDb = -60.0
    private var bargeRun = 0
    private var bargeMiss = 0
    private var speakStartNs = 0L
    /**
     * How loud the user's own questions reach the mic, in dBFS, smoothed over turns (NaN until the
     * first). Barge-in needs speech near that level: someone talking across the room is quieter
     * than the person holding the phone, and in a busy room they kept cutting Argus off.
     */
    @Volatile private var userDb = Double.NaN
    /**
     * This session's speaker level: the "Hey Argus" that woke it, else [userDb], else (until the
     * first utterance of a tapped session) unknown. Voices well below it are the room, not the user:
     * they neither count as the question nor keep the turn from ending.
     */
    @Volatile private var nearDb = Double.NaN
    /** This utterance's audio so far, and the previous one's, for when the user turns out not to be done. */
    private val utterance = ArrayList<FloatArray>()
    private var lastUtterance: List<FloatArray> = emptyList()
    private var speechDbSum = 0.0
    private var speechFrames = 0
    @Volatile private var replyId: String? = null
    /** When listening last ended on its own, for telling a late "I'm done" tap from a stop. */
    @Volatile private var endpointNs = 0L
    private var speechEndNs = 0L
    private var heardMs: Double? = null

    /** 0..1 for the grille: the mic while listening, Argus's voice while speaking. */
    fun level(): Float = when (_state.value) {
        VoiceState.LISTENING -> micLevel
        VoiceState.SPEAKING -> out?.level() ?: 0f
        else -> 0f
    }

    /** The talk key: start listening, finish the utterance now, or stop Argus talking. */
    fun tap() {
        when (_state.value) {
            VoiceState.IDLE -> start(quiet = false)
            VoiceState.LISTENING -> endRequested = true
            VoiceState.THINKING, VoiceState.SPEAKING -> {
                // People tap to say they're done; if Argus stopped listening on its own a moment
                // earlier, that tap lands here and must not throw the question away.
                if (_state.value == VoiceState.THINKING && System.nanoTime() - endpointNs < TAP_GRACE_MS * 1_000_000) return
                out?.stop()
                assistant.stop()
                endSession()
            }
        }
    }

    /** Stops everything: listening, thinking and speaking. */
    fun cancel() {
        if (!sessionOpen) return
        out?.stop()
        if (_state.value == VoiceState.THINKING || _state.value == VoiceState.SPEAKING) assistant.stop()
        endSession()
    }

    /** Voice can run: both the model and the speech models are loaded. */
    val ready: Boolean get() = engine.state.value is EngineState.Ready && speech.state.value is SpeechState.Ready

    /**
     * Starts a turn because "Hey Argus" was heard. If no question follows within 3 s it ends without
     * a word: that silence is the second check against false wakes.
     */
    fun startFromWake(wakeDb: Double) = start(quiet = true, near = wakeDb, wake = true)

    @Volatile private var quiet = false

    /** This session began with "Hey Argus". */
    @Volatile private var fromWake = false

    private fun start(quiet: Boolean, near: Double = userDb, wake: Boolean = false) {
        if (!ready || sessionOpen) return
        this.quiet = quiet
        fromWake = wake
        nearDb = near
        sessionOpen = true
        val mine = ++session
        try {
            route.begin()
            ArgusService.useMicrophone(context)
            frames.clear()
            mic = MicCapture { if (!frames.offer(it)) Log.w(TAG, "Voice thread is behind; dropped a frame") }.also { it.start() }
        } catch (t: Throwable) {
            Log.e(TAG, "Voice start failed", t)
            _events.tryEmit(VoiceEvent.Failed(t.message ?: "Microphone unavailable"))
            endSession()
            return
        }
        speech.warmUp()
        preRoll.clear()
        beginListening(preRoll = emptyList())
        worker = Thread({ loop(mine) }, "argus-voice").apply { start() }
    }

    private fun endSession() {
        if (!sessionOpen) return
        sessionOpen = false
        mic?.stop()
        mic = null
        out?.stop()
        out = null
        route.end()
        _partial.value = ""
        _state.value = VoiceState.IDLE
    }

    // ---- Voice thread -------------------------------------------------------------------------

    private fun loop(mine: Int) {
        fun current() = sessionOpen && session == mine
        try {
            while (current()) {
                val frame = frames.poll(100, TimeUnit.MILLISECONDS) ?: continue
                val db = dbfs(frame)
                micLevel = ((db + 60) / 50).toFloat().coerceIn(0f, 1f)
                val p = speech.vad.probability(frame)
                preRoll.addLast(frame)
                if (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
                when (_state.value) {
                    VoiceState.LISTENING -> listen(frame, p, db)
                    VoiceState.THINKING, VoiceState.SPEAKING -> watchForBargeIn(p, db)
                    VoiceState.IDLE -> Unit
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Voice loop failed", t)
            _events.tryEmit(VoiceEvent.Failed(t.message ?: t::class.simpleName.orEmpty()))
        } finally {
            if (session == mine) {
                stream?.close()
                stream = null
                if (sessionOpen) endSession()
            }
        }
    }

    private fun beginListening(preRoll: List<FloatArray>) {
        stream?.close()
        speech.vad.reset()
        stream = speech.asr.Stream { _partial.value = it }
        preRoll.forEach { stream?.push(it) }
        utterance.clear()
        utterance.addAll(preRoll)
        listenStartNs = System.nanoTime()
        heardSpeech = preRoll.isNotEmpty()
        speechRun = 0
        silenceMs = 0
        speechDbSum = 0.0
        speechFrames = 0
        endRequested = false
        _partial.value = ""
        _state.value = VoiceState.LISTENING
    }

    private fun listen(frame: FloatArray, p: Float, db: Double) {
        stream?.push(frame)
        if (utterance.size < MAX_UTTERANCE_FRAMES) utterance.add(frame)
        if (p > 0.5f && (nearDb.isNaN() || db > nearDb - LISTEN_MARGIN_DB)) {
            speechDbSum += db
            speechFrames++
        }
        val near = nearDb.isNaN() || db > nearDb - LISTEN_MARGIN_DB
        speechRun = if (p > 0.5f && near) speechRun + 1 else 0
        if (speechRun >= 3) quiet = false
        if (speechRun >= 3) heardSpeech = true
        if (heardSpeech) silenceMs = if (p < 0.35f || !near) silenceMs + FRAME_MS else 0
        val elapsedMs = (System.nanoTime() - listenStartNs) / 1_000_000
        when {
            endRequested || (heardSpeech && silenceMs >= hangoverMs) || elapsedMs > MAX_UTTERANCE_MS -> finishUtterance()
            !heardSpeech && elapsedMs > (if (quiet) WAKE_NO_SPEECH_MS else NO_SPEECH_MS) -> {
                if (!quiet) _events.tryEmit(VoiceEvent.NotHeard)
                endSession()
            }
        }
    }

    private fun finishUtterance() {
        lastUtterance = utterance.toList()
        speakStartNs = 0L
        endpointNs = if (endRequested) 0L else System.nanoTime()
        speechEndNs = System.nanoTime() - silenceMs * 1_000_000L
        val text = stream?.finish().orEmpty()
        stream?.close()
        stream = null
        heardMs = (System.nanoTime() - speechEndNs) / 1e6
        if (text.isBlank()) {
            _events.tryEmit(VoiceEvent.NotHeard)
            endSession()
            return
        }
        // After a wake, the tail of the phrase or a repeat of it ("A. August." on the phone, when the
        // dark screen gave no sign Argus had heard) is not the question: keep listening for that.
        if (fromWake && isWakeEcho(text)) {
            Log.i(TAG, "Ignoring \"$text\": the wake phrase again")
            beginListening(preRoll = emptyList())
            return
        }
        _partial.value = ""
        _state.value = VoiceState.THINKING
        val level = if (speechFrames >= MIN_LEVEL_FRAMES) speechDbSum / speechFrames else null
        // Up quickly, down slowly: one question from a distance shouldn't open the gate to the room.
        level?.let { l -> userDb = if (userDb.isNaN()) l else if (l > userDb) (userDb + l) / 2 else userDb * 0.85 + l * 0.15 }
        if (nearDb.isNaN()) nearDb = level ?: Double.NaN
        floorDb = -60.0
        bargeRun = 0
        bargeMiss = 0
        replyId = null
        val endNs = speechEndNs
        val heard = heardMs
        var firstTextMs: Double? = null
        val speaker = SpeechOut(
            speech.tts, speech.ttsRate, route.attributes,
            onFirstAudio = {
                val spoken = (System.nanoTime() - endNs) / 1e6
                speakStartNs = System.nanoTime()
                if (sessionOpen) _state.value = VoiceState.SPEAKING
                replyId?.let { id -> assistant.annotate(id) { it.copy(spokenMs = spoken) } }
                Log.i(TAG, "Voice turn: heard %.0f ms, first text to speak %s ms, first audio %.0f ms after speech end; speech %s dBFS"
                    .format(heard ?: 0.0, firstTextMs?.let { "%.0f".format(it) } ?: "-", spoken, level?.let { "%.0f".format(it) } ?: "-"))
            },
            onFinished = { endSession() },
        )
        out = speaker
        val chunker = SpeechChunker(firstWords = speech.firstWords) {
            if (firstTextMs == null) firstTextMs = (System.nanoTime() - endNs) / 1e6
            speaker.say(it)
        }
        assistant.send(
            text,
            screen = screenContext?.invoke(),
            hooks = Assistant.Hooks(
                onReplyCreated = { id ->
                    replyId = id
                    assistant.annotate(id) { it.copy(heardMs = heard) }
                },
                onDelta = chunker::add,
                onFiller = { speaker.say(SpeechChunker.Chunk(it, 0, 0)) },
                onComplete = { ok ->
                    if (ok) chunker.finish()
                    speaker.endOfText()
                    if (!ok && speaker === out && _state.value == VoiceState.THINKING) endSession()
                },
            ),
        )
    }

    /** While Argus thinks or talks: a voice well above the echo floor, sustained, means the user cut in. */
    private fun watchForBargeIn(p: Float, db: Double) {
        if (p < 0.2f) floorDb = floorDb * 0.95 + db * 0.05
        val sinceSpeakMs = if (speakStartNs == 0L) Long.MAX_VALUE else (System.nanoTime() - speakStartNs) / 1_000_000
        val echoGate = floorDb + if (_state.value == VoiceState.SPEAKING && sinceSpeakMs < 500) 30 else 14
        val nearGate = if (nearDb.isNaN()) Double.NEGATIVE_INFINITY else nearDb - NEAR_MARGIN_DB
        val gate = max(echoGate, nearGate)
        if (p > 0.6f && db > gate) {
            bargeRun++
            bargeMiss = 0
        } else if (++bargeMiss > 1) {
            bargeRun = 0
        }
        if (bargeRun * FRAME_MS >= BARGE_IN_MS) {
            Log.i(TAG, "Barge-in at %.0f dBFS (echo floor %.0f, speaker %.0f)".format(db, floorDb, nearDb))
            bargeIn()
        }
    }

    private fun bargeIn() {
        val speaker = out
        out = null
        val silentSoFar = speakStartNs == 0L
        val spokenChars = speaker?.stop() ?: 0
        speakStartNs = 0L
        val reply = replyId
        if (silentSoFar && reply != null) {
            // Argus hasn't said a word, so this is the same question: the user paused mid-sentence and went
            // on ("Convert one litre into… millilitres" became "Convert one liter into." and "Bismillah.").
            // Take the half-made answer back and transcribe the whole question again, both parts together.
            Log.i(TAG, "The user went on after a pause; asking the whole question again")
            assistant.retract(reply)
            val earlier = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<FloatArray, Boolean>()).apply { addAll(lastUtterance) }
            beginListening(lastUtterance + preRoll.filterNot { it in earlier })
            return
        }
        replyId?.let { assistant.interrupt(it, spokenChars) } ?: assistant.stop()
        // Keep the onset of the user's speech: it began a few frames before the trigger.
        beginListening(preRoll.toList())
    }

    private fun isWakeEcho(text: String): Boolean =
        text.lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }.all { it in WAKE_ECHO }

    private fun dbfs(frame: FloatArray): Double {
        var sum = 0.0
        for (s in frame) sum += s * s
        val rms = sqrt(sum / frame.size)
        return 20 * log10(max(rms, 1e-6))
    }

    private companion object {
        const val TAG = "Argus"
        const val FRAME_MS = 32
        const val PRE_ROLL_FRAMES = 16 // about half a second
        const val BARGE_IN_MS = 200
        const val TAP_GRACE_MS = 1500L
        /** Barge-in must come within this many dB of how loud the user's questions are. */
        const val NEAR_MARGIN_DB = 10.0
        /** While listening, speech more than this far below the speaker's level is the room. */
        const val LISTEN_MARGIN_DB = 15.0
        /** How Moonshine hears "Hey Argus" or a piece of it. */
        val WAKE_ECHO = setOf("hey", "hi", "a", "ok", "okay", "argus", "august", "angus", "argos", "arcus", "argue", "us")
        /** Speech frames (32 ms) needed before a turn's loudness counts. */
        const val MIN_LEVEL_FRAMES = 10
        const val NO_SPEECH_MS = 7000L
        const val WAKE_NO_SPEECH_MS = 3000L
        const val MAX_UTTERANCE_MS = 30_000L
        const val MAX_UTTERANCE_FRAMES = (MAX_UTTERANCE_MS / FRAME_MS).toInt() + PRE_ROLL_FRAMES
    }
}
