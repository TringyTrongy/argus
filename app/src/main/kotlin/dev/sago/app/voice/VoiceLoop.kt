package dev.sago.app.voice

import android.content.Context
import android.util.Log
import dev.sago.app.chat.Assistant
import dev.sago.app.chat.ScreenContext
import dev.sago.app.engine.SagoService
import dev.sago.app.engine.EngineHost
import dev.sago.app.engine.EngineState
import dev.sago.core.speech.MoonshineAsr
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
 * sentence by sentence while it is still being written. The microphone stays open while Sago
 * talks; if the user speaks over it (barge-in), Sago stops, marks the answer at the cut, and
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
    /** "Only my voice": whose speech counts. */
    private val voiceId: VoiceId,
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
    /** This session's microphone frames: a new queue, or the wake word's, handed over with its mic. */
    @Volatile private var frames = LinkedBlockingQueue<FloatArray>(1024)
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
     * than the person holding the phone, and in a busy room they kept cutting Sago off.
     */
    @Volatile private var userDb = Double.NaN
    /**
     * This session's speaker level: the "Hey Sago" that woke it, else [userDb], else (until the
     * first utterance of a tapped session) unknown. Voices well below it are the room, not the user:
     * they neither count as the question nor keep the turn from ending.
     */
    @Volatile private var nearDb = Double.NaN
    /** This utterance's audio so far, and the previous one's, for when the user turns out not to be done. */
    private val utterance = ArrayList<FloatArray>()
    /** Per frame of [utterance]: the VAD heard speech (true where unknown, e.g. the wake word's audio). */
    private val utteranceSpeech = ArrayList<Boolean>()
    private var lastSpeech = BooleanArray(0)
    private var lastUtterance: List<FloatArray> = emptyList()
    private var speechDbSum = 0.0
    private var speechFrames = 0
    @Volatile private var replyId: String? = null
    /** The user went on before the reply was created: take it back as soon as it is. */
    @Volatile private var retractOnCreate = false
    /** When listening last ended on its own, for telling a late "I'm done" tap from a stop. */
    @Volatile private var endpointNs = 0L
    private var speechEndNs = 0L
    private var heardMs: Double? = null

    /** 0..1 for the grille: the mic while listening, Sago's voice while speaking. */
    fun level(): Float = when (_state.value) {
        VoiceState.LISTENING -> micLevel
        VoiceState.SPEAKING -> out?.level() ?: 0f
        else -> 0f
    }

    /** The talk key: start listening, finish the utterance now, or stop Sago talking. */
    fun tap() {
        when (_state.value) {
            VoiceState.IDLE -> start(quiet = false)
            VoiceState.LISTENING -> endRequested = true
            VoiceState.THINKING, VoiceState.SPEAKING -> {
                // People tap to say they're done; if Sago stopped listening on its own a moment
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

    /**
     * Voice can run: the speech models are loaded and the model is loaded or loading. A question
     * asked during a model swap waits for it; "Hey Sago" on a locked phone used to be dropped while
     * the screen-off swap to E4B ran.
     */
    val ready: Boolean get() = engine.state.value.let { it is EngineState.Ready || it is EngineState.Loading } &&
        speech.state.value is SpeechState.Ready

    /**
     * Starts a turn because "Hey Sago" was heard, on the wake word's still-running mic, with the
     * phrase's audio so far: "Hey Sago, what's the time?" can come in one breath. If no question
     * follows within a few seconds it ends without a word. False if no turn could start (the mic is
     * then still the caller's).
     */
    fun startFromWake(handoff: WakeHandoff): Boolean = start(quiet = true, near = handoff.levelDb, handoff = handoff)

    @Volatile private var quiet = false

    /** This session began with "Hey Sago". */
    @Volatile private var fromWake = false

    private fun start(quiet: Boolean, near: Double = userDb, handoff: WakeHandoff? = null): Boolean {
        if (!ready || sessionOpen) return false
        this.quiet = quiet
        othersHeard = 0
        bargeCheck = null
        fromWake = handoff != null
        nearDb = near
        sessionOpen = true
        val mine = ++session
        try {
            if (handoff != null) {
                // Same queue, same order: what was said while the wake word decided is still in it.
                frames = handoff.frames
                mic = handoff.mic
            }
            route.begin()
            SagoService.useMicrophone(context)
            if (handoff == null) {
                val queue = LinkedBlockingQueue<FloatArray>(1024)
                frames = queue
                mic = MicCapture { if (!queue.offer(it)) Log.w(TAG, "Voice thread is behind; dropped a frame") }.also { it.start() }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Voice start failed", t)
            _events.tryEmit(VoiceEvent.Failed(t.message ?: "Microphone unavailable"))
            endSession()
            return true // the session took the mic and closed it
        }
        speech.warmUp()
        preRoll.clear()
        _state.value = VoiceState.LISTENING
        // Transcripts are taken over on the voice thread, so the caller (the wake word's handler,
        // which still has to light the screen) isn't kept waiting.
        worker = Thread({
            when {
                handoff == null -> beginListening(preRoll = emptyList())
                handoff.text != null -> {
                    // The speaker had paused: the wake word's transcript is the whole utterance.
                    beginListening(preRoll = emptyList(), wake = true)
                    utterance.addAll(handoff.audio)
                    repeat(handoff.audio.size) { utteranceSpeech.add(true) }
                    finishUtterance(given = handoff.text, endNs = handoff.speechEndNs, givenFinal = handoff.final)
                }
                // Mid-sentence: carry on the open transcript; after Parakeet, keep the audio for the final
                // pass and let Moonshine show only what comes next.
                else -> beginListening(preRoll = handoff.audio, adopted = handoff.stream, wake = true, push = !handoff.final)
            }
            loop(mine, frames)
        }, "sago-voice").apply { start() }
        return true
    }

    /** Command mode began: a session stays open, listening, even when it began from a typed request. */
    fun startControl() {
        commandAtNs = System.nanoTime()
        if (!sessionOpen) start(quiet = true)
    }

    /**
     * Command mode: when the owner last asked for something or Sago last answered. Its quiet timeout runs
     * from here, not from the latest sound: in a noisy room someone else's talk, turned away by "only my
     * voice", restarted listening every few seconds and kept the mic open for good.
     */
    @Volatile private var commandAtNs = 0L

    /** Command mode ended: stop listening now; a reply being spoken finishes first. */
    fun stopControl() {
        if (sessionOpen && _state.value == VoiceState.LISTENING) endSession()
    }

    /** Command mode: once the reply is spoken, listen again rather than end (set off the voice thread). */
    @Volatile private var listenAgain = false

    /** The reply is over: in command mode, listen for the next thing to do; otherwise the session ends. */
    private fun replyDone() {
        commandAtNs = System.nanoTime()
        if (ControlMode.active.value && sessionOpen) listenAgain = true else endSession()
    }

    private fun endSession() {
        if (!sessionOpen) return
        ControlMode.exit("the voice session ended")
        sessionOpen = false
        listenAgain = false
        mic?.stop()
        mic = null
        out?.stop()
        out = null
        route.end()
        _partial.value = ""
        _state.value = VoiceState.IDLE
    }

    // ---- Voice thread -------------------------------------------------------------------------

    private fun loop(mine: Int, frames: LinkedBlockingQueue<FloatArray>) {
        fun current() = sessionOpen && session == mine
        try {
            var starvedMs = 0
            while (current()) {
                val frame = frames.poll(100, TimeUnit.MILLISECONDS)
                if (frame == null) {
                    // Every way out of listening runs per frame: a mic that stops delivering would
                    // leave the session listening for good.
                    starvedMs += 100
                    if (starvedMs >= MIC_STARVED_MS && _state.value == VoiceState.LISTENING) {
                        Log.w(TAG, "The microphone stopped delivering audio; ending the turn")
                        endSession()
                    }
                    continue
                }
                starvedMs = 0
                val db = dbfs(frame)
                micLevel = ((db + 60) / 50).toFloat().coerceIn(0f, 1f)
                val p = speech.vad.probability(frame)
                preRoll.addLast(frame)
                if (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
                if (listenAgain) {
                    listenAgain = false
                    if (_state.value != VoiceState.LISTENING) beginListening(preRoll = emptyList())
                }
                when (_state.value) {
                    VoiceState.LISTENING -> listen(frame, p, db)
                    VoiceState.THINKING, VoiceState.SPEAKING -> watchForBargeIn(frame, p, db)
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

    /**
     * Starts an utterance from [preRoll], or carries on the wake word's [adopted] stream, which has
     * already transcribed it. [wake]: this utterance holds the wake phrase, so everything up to it,
     * however far in, is the room rather than the question.
     */
    private fun beginListening(preRoll: List<FloatArray>, adopted: MoonshineAsr.Stream? = null, wake: Boolean = false, push: Boolean = true, verified: Boolean = false) {
        if (stream !== adopted) stream?.close()
        ownerVerified = verified
        speech.vad.reset()
        wakeLead = wake
        val onText: (String) -> Unit = { _partial.value = stripWake(it) }
        stream = adopted?.also { it.onText = onText } ?: speech.asr.Stream(onText).also { s -> if (push) preRoll.forEach { s.push(it) } }
        utterance.clear()
        utterance.addAll(preRoll)
        utteranceSpeech.clear()
        repeat(preRoll.size) { utteranceSpeech.add(true) }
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
        if (utterance.size < MAX_UTTERANCE_FRAMES) {
            utterance.add(frame)
            utteranceSpeech.add(p > 0.5f)
        }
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
            endRequested || (heardSpeech && silenceMs >= endSilenceMs()) || (heardSpeech && elapsedMs > MAX_UTTERANCE_MS) -> finishUtterance()
            // Command mode waits longer for the next thing to do, then ends rather than keep the mic open.
            // Timed from command mode's start too: entered over an open session, the voice thread can get here
            // before startControl() has run, and on the phone it ended at once, "quiet for 30 s".
            ControlMode.active.value -> if (!heardSpeech && System.nanoTime() - maxOf(commandAtNs, ControlMode.sinceNs) > ControlMode.IDLE_MS * 1_000_000) {
                ControlMode.exit("quiet for ${ControlMode.IDLE_MS / 1000} s")
                endSession()
            }
            !heardSpeech && elapsedMs > (if (quiet) WAKE_NO_SPEECH_MS else NO_SPEECH_MS) -> {
                if (!quiet) _events.tryEmit(VoiceEvent.NotHeard)
                endSession()
            }
        }
    }

    /** This utterance began with the wake word's window (voice thread). */
    private var wakeLead = false

    /** "Only my voice": this utterance began as a barge-in that was already judged the owner's. */
    private var ownerVerified = false

    /** The last few utterances' audio, for the development ASR benchmark; never saved. */
    private val recent = java.util.ArrayDeque<List<FloatArray>>()

    /** Debug builds: runs every recognizer on the last few things the user said and logs the results. */
    fun benchmarkAsr() {
        val clips = synchronized(recent) { recent.toList() }.mapIndexed { i, frames ->
            val out = FloatArray(frames.sumOf { it.size })
            var at = 0
            for (f in frames) { f.copyInto(out, at); at += f.size }
            "utterance ${i + 1}" to out
        }
        speech.benchmarkAsr(clips)
    }

    private fun stripWake(text: String) = if (wakeLead) WakePhrase.strip(text, Int.MAX_VALUE) else WakePhrase.strip(text)

    /** Ends the utterance with its transcript ([given] when the wake word already finished it) and answers. */
    private fun finishUtterance(given: String? = null, endNs: Long? = null, givenFinal: Boolean = false) {
        lastUtterance = utterance.toList()
        lastSpeech = utteranceSpeech.toBooleanArray()
        synchronized(recent) {
            recent.addLast(lastUtterance)
            while (recent.size > RECENT_UTTERANCES) recent.removeFirst()
        }
        speakStartNs = 0L
        endpointNs = if (endRequested) 0L else System.nanoTime()
        speechEndNs = endNs ?: (System.nanoTime() - silenceMs * 1_000_000L)
        val moonshine = given ?: stream?.finish().orEmpty()
        stream?.close()
        stream = null
        // "Hey Sago" isn't part of the question. Said alone (with a pause before the question), or
        // repeated in pieces ("A. August." on the phone when the dark screen gave no sign it had
        // heard), it means: keep listening. Moonshine decides that: it is biased toward the name.
        val moonQuestion = stripWake(moonshine)
        if (moonshine.isNotBlank() && (moonQuestion.isBlank() || (fromWake && WakePhrase.isOnlyWake(moonQuestion)))) {
            heardMs = (System.nanoTime() - speechEndNs) / 1e6
            Log.i(TAG, "Heard \"$moonshine\": only the wake phrase, listening for the question")
            beginListening(preRoll = emptyList())
            return
        }
        // "Only my voice": someone else's talk is cut out of the question, or the whole utterance
        // ignored when none of it is the owner's.
        // A barge-in already checked: on the phone the same words, with Sago's voice still in the first
        // half second, scored 0.48 to 0.52 and were ignored.
        val owners = if (ownerVerified) null else voiceId.ownersPart(lastUtterance, lastSpeech)
        if (owners != null && owners.isEmpty()) {
            // In command mode someone else talking doesn't end it: the owner is still there, giving orders.
            if (++othersHeard >= MAX_OTHERS && !ControlMode.active.value) {
                Log.i(TAG, "Heard \"$moonshine\" in someone else's voice; ending the turn")
                endSession()
                return
            }
            Log.i(TAG, "Heard \"$moonshine\" in someone else's voice; still listening")
            beginListening(preRoll = emptyList())
            return
        }
        // The words themselves come from Parakeet when it is loaded: far fewer mistakes on the phone.
        val heardText = WakePhrase.tidy(
            when {
                owners != null -> speech.finalTranscript(owners, moonshine).also { Log.i(TAG, "Kept the owner's part: \"$it\"") } ?: moonshine
                givenFinal -> moonshine
                else -> speech.finalTranscript(lastUtterance, moonshine) ?: moonshine
            },
        )
        heardMs = (System.nanoTime() - speechEndNs) / 1e6
        if (heardText.isBlank()) {
            if (ControlMode.active.value) {
                beginListening(preRoll = emptyList())
                return
            }
            _events.tryEmit(VoiceEvent.NotHeard)
            endSession()
            return
        }
        var text = stripWake(heardText)
        // Moonshine heard the phrase at the start but Parakeet spelt the name its own way.
        if (wakeLead && text == heardText.trim() && moonQuestion != moonshine.trim()) text = WakePhrase.stripLoose(heardText)
        if (text.isBlank()) {
            Log.i(TAG, "Heard \"$heardText\": only the wake phrase, listening for the question")
            beginListening(preRoll = emptyList())
            return
        }
        // "Stop", "never mind", "thanks": nothing for the model to answer. In command mode they end it, with a
        // word from Sago, so they go on as a command.
        if (!ControlMode.active.value && Interjections.dismisses(text)) {
            Log.i(TAG, "Heard \"$text\": nothing to answer; done")
            endSession()
            return
        }
        if (Interjections.holds(text)) {
            Log.i(TAG, "Heard \"$text\": waiting for the rest")
            beginListening(preRoll = emptyList(), verified = ownerVerified)
            return
        }
        _partial.value = ""
        _state.value = VoiceState.THINKING
        commandAtNs = System.nanoTime()
        val level = if (speechFrames >= MIN_LEVEL_FRAMES) speechDbSum / speechFrames else null
        // Up quickly, down slowly: one question from a distance shouldn't open the gate to the room.
        level?.let { l -> userDb = if (userDb.isNaN()) l else if (l > userDb) (userDb + l) / 2 else userDb * 0.85 + l * 0.15 }
        if (nearDb.isNaN()) nearDb = level ?: Double.NaN
        floorDb = -60.0
        bargeRun = 0
        bargeMiss = 0
        replyId = null
        retractOnCreate = false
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
            onFinished = { replyDone() },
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
                    if (retractOnCreate) {
                        // The user went on before this reply existed: it answers half a question.
                        retractOnCreate = false
                        assistant.retract(id)
                    } else {
                        replyId = id
                        assistant.annotate(id) { it.copy(heardMs = heard) }
                    }
                },
                onDelta = chunker::add,
                onFiller = { speaker.say(SpeechChunker.Chunk(it, 0, 0)) },
                onComplete = { ok ->
                    if (ok) chunker.finish()
                    speaker.endOfText()
                    if (!ok && speaker === out && _state.value == VoiceState.THINKING) replyDone()
                },
            ),
        )
    }

    /** "Only my voice": a barge-in being checked, with its speech so far (voice thread). */
    private var bargeCheck: ArrayList<FloatArray>? = null
    /** The same barge-in's audio, pauses included, for a transcript when it is too short for a voice check. */
    private val bargeAll = ArrayList<FloatArray>()
    /** After someone else talked over Sago: no barge-in checks until then, so their talk isn't checked every 200 ms. */
    private var bargeQuietUntilNs = 0L
    /** Utterances this session that were someone else's; after a few the session ends (a TV, a conversation nearby). */
    private var othersHeard = 0

    /** While Sago thinks or talks: a voice well above the echo floor, sustained, means the user cut in. */
    private fun watchForBargeIn(frame: FloatArray, p: Float, db: Double) {
        bargeCheck?.let { audio ->
            // Whose voice is it? Collect a second of it, then decide; Sago keeps talking meanwhile.
            bargeAll.add(frame)
            if (p > 0.5f) { audio.add(frame); bargeMiss = 0 } else if (p < 0.35f) bargeMiss++
            if (audio.size >= BARGE_CHECK_FRAMES || bargeMiss > BARGE_CHECK_MISS) {
                bargeCheck = null
                bargeRun = 0
                bargeMiss = 0
                val owner = voiceId.check(audio, "barge-in", easing = VoiceId.OVER_SAGO_EASING)
                // Too short to tell whose voice: a word meaning stop or wait cuts in; a cough, a knock or
                // a word of Sago's own leaking past the echo canceller doesn't. On the phone, short
                // sounds of 0.3 to 0.7 s cut two replies off mid-sentence.
                val cut = owner ?: speech.finalTranscript(bargeAll, "")?.let { said ->
                    Interjections.cutsIn(said).also { Log.i(TAG, "Short sound over Sago, \"$said\": ${if (it) "cutting in" else "carrying on"}") }
                } ?: true
                bargeAll.clear()
                if (cut) bargeIn(verified = true)
                else {
                    if (owner == false) Log.i(TAG, "Talk over Sago in someone else's voice; carrying on")
                    bargeQuietUntilNs = System.nanoTime() + BARGE_COOLDOWN_MS * 1_000_000
                }
            }
            return
        }
        if (System.nanoTime() < bargeQuietUntilNs) return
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
            if (voiceId.active) {
                bargeCheck = ArrayList(preRoll.toList().takeLast(bargeRun + 2))
                bargeAll.clear()
                bargeAll.addAll(preRoll.toList().takeLast(bargeRun + 4))
                bargeMiss = 0
            } else {
                bargeIn()
            }
        }
    }

    /**
     * Silence that ends an utterance: longer when the words so far can't be the end of a sentence
     * ("Who's the", "the capital of"). On the phone "Who's the… Chief Minister… Tamil Nadu" became
     * three questions.
     */
    private fun endSilenceMs(): Int {
        val last = _partial.value.lowercase().trimEnd(' ', ',', '.', '?', '!').substringAfterLast(' ').replace("'", "")
        return if (last in DANGLING) UNFINISHED_HANGOVER_MS else hangoverMs
    }

    private fun bargeIn(verified: Boolean = false) {
        val speaker = out
        out = null
        val silentSoFar = speakStartNs == 0L
        val spokenChars = speaker?.stop() ?: 0
        speakStartNs = 0L
        val reply = replyId
        val sinceEndMs = (System.nanoTime() - speechEndNs) / 1_000_000
        // No reply yet means the question went out a moment ago: on the phone the user went on 14 ms
        // after the endpoint, and "…in its latest" and "Monetary policy." were answered separately.
        if ((reply != null || _state.value == VoiceState.THINKING) && (silentSoFar || sinceEndMs < CONTINUE_MS)) {
            // The same question: the user paused mid-sentence and went on ("Convert one litre into…
            // millilitres" became "Convert one liter into." and "Bismillah."). Sago may have begun to
            // answer the first half; take that back and transcribe the whole question again.
            Log.i(TAG, "The user went on %d ms after a pause; asking the whole question again".format(sinceEndMs))
            if (reply != null) assistant.retract(reply) else retractOnCreate = true
            val earlier = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<FloatArray, Boolean>()).apply { addAll(lastUtterance) }
            beginListening(lastUtterance + preRoll.filterNot { it in earlier }, verified = verified)
            return
        }
        replyId?.let { assistant.interrupt(it, spokenChars) } ?: assistant.stop()
        // Keep the onset of the user's speech: it began a few frames before the trigger.
        beginListening(preRoll.toList(), verified = verified)
    }

    private fun dbfs(frame: FloatArray): Double {
        var sum = 0.0
        for (s in frame) sum += s * s
        val rms = sqrt(sum / frame.size)
        return 20 * log10(max(rms, 1e-6))
    }

    private companion object {
        const val TAG = "Sago"
        const val FRAME_MS = 32
        const val PRE_ROLL_FRAMES = 16 // about half a second
        const val BARGE_IN_MS = 200
        /** "Only my voice": speech frames (about a second) heard before a barge-in is judged. */
        const val BARGE_CHECK_FRAMES = 31
        /** Quiet frames that end a barge-in being checked early. */
        const val BARGE_CHECK_MISS = 12
        const val BARGE_COOLDOWN_MS = 1500L
        /** Someone else's utterances in one session before Sago stops listening. */
        const val MAX_OTHERS = 2
        const val TAP_GRACE_MS = 1500L
        /** Speaking again this soon after a pause continues the question, even over the start of an answer. */
        const val CONTINUE_MS = 2000L
        /** Silence that ends an utterance whose last word leaves it unfinished. */
        const val UNFINISHED_HANGOVER_MS = 1000
        /** Words a finished question doesn't end on. */
        val DANGLING = setOf(
            "the", "a", "an", "of", "to", "in", "on", "at", "for", "with", "from", "by", "about", "into", "than",
            "and", "or", "but", "so", "because", "if", "that", "is", "are", "was", "were", "my", "your", "his", "her",
            "their", "our", "its", "whats", "whos", "what", "who", "how", "where", "when", "which", "why", "um", "uh",
            "latest", "new", "current", "recent", "upcoming",
        )
        /** Barge-in must come within this many dB of how loud the user's questions are. */
        const val NEAR_MARGIN_DB = 10.0
        /** While listening, speech more than this far below the speaker's level is the room. */
        const val LISTEN_MARGIN_DB = 15.0
        /** Speech frames (32 ms) needed before a turn's loudness counts. */
        const val MIN_LEVEL_FRAMES = 10
        const val NO_SPEECH_MS = 7000L
        const val WAKE_NO_SPEECH_MS = 4000L
        const val RECENT_UTTERANCES = 6
        /** No audio at all for this long while listening: the mic is gone. */
        const val MIC_STARVED_MS = 2000
        const val MAX_UTTERANCE_MS = 30_000L
        const val MAX_UTTERANCE_FRAMES = (MAX_UTTERANCE_MS / FRAME_MS).toInt() + PRE_ROLL_FRAMES
    }
}
