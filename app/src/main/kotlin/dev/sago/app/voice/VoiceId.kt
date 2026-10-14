package dev.sago.app.voice

import android.content.Context
import android.util.Log
import dev.sago.app.settings.Settings
import dev.sago.core.speech.SpeakerId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * "Only my voice": the owner's voiceprint, made from a few sentences they read in Settings, and
 * the checks against it. With it on, other voices don't wake Sago, don't join the owner's question
 * and don't cut Sago off. The voiceprint is 256 numbers in app storage; no audio is kept.
 *
 * When a check can't be made (too little audio, no model, no voiceprint) the speech counts as the
 * owner's: wrongly ignoring the owner is worse than now and then hearing someone else.
 */
class VoiceId(context: Context, private val speech: SpeechHost, private val settings: Settings) {

    private val file = File(context.filesDir, "voice/owner.print")
    @Volatile private var print: FloatArray? = null
    /** The owner's own threshold, set at training from how their sentences scored against each other. */
    @Volatile private var base = THRESHOLD

    init {
        // A threshold saved by an earlier, stricter version is brought down to today's ceiling.
        read()?.let { (p, b) -> print = p; base = b.coerceAtMost(THRESHOLD) }
    }

    private val _enrolled = MutableStateFlow(print != null)
    val enrolled: StateFlow<Boolean> = _enrolled.asStateFlow()

    /** The checks run: the setting is on, the voice is trained and the model is loaded. */
    val active: Boolean get() = settings.onlyMyVoice.value && print != null && speech.speaker != null

    /** How much [samples] sound like the owner (about 1 for them, near 0 for others); null when it can't be told. */
    fun similarity(samples: FloatArray): Float? {
        val p = print ?: return null
        val s = speech.speaker ?: return null
        if (samples.size < MIN_SAMPLES) return null
        val e = runCatching { s.embed(samples) }.onFailure { Log.w(TAG, "Voiceprint failed", it) }.getOrNull() ?: return null
        return SpeakerId.similarity(p, e)
    }

    /** True unless the check is on and [frames] are clearly someone else's voice. [what] is for the log. */
    fun isOwner(frames: List<FloatArray>, what: String): Boolean = check(frames, what) ?: true.also {
        if (active) Log.i(TAG, "Voice check (%s, %.1f s): too little speech to tell; counted as the owner's".format(what, frames.size * FRAME_S))
    }

    /**
     * Whether [frames] are the owner's voice; null when the check is off or there is too little speech
     * to tell. [easing] lowers the bar, for speech heard over Sago's own voice.
     */
    fun check(frames: List<FloatArray>, what: String, easing: Float = 0f): Boolean? {
        if (!active) return null
        val t0 = System.nanoTime()
        val samples = concat(frames)
        val sim = similarity(samples) ?: return null
        val ok = sim >= thresholdFor(samples.size, base) - easing
        Log.i(TAG, "Voice check (%s, %.1f s): %.2f, %s (%.0f ms)".format(what, frames.size * FRAME_S, sim, if (ok) "the owner" else "someone else", (System.nanoTime() - t0) / 1e6))
        return ok
    }

    /**
     * The owner's part of an utterance: [frames], with [speech] marking which frames are speech, cut
     * at pauses into stretches that are checked one by one. Null when it is all the owner's (or can't
     * be told), empty when none of it is.
     */
    fun ownersPart(frames: List<FloatArray>, speech: BooleanArray): List<FloatArray>? {
        if (!active) return null
        return keep(frames, speech, ::similarity, threshold = { thresholdFor(it, base) }, log = { Log.i(TAG, it) })
    }

    /** The similarity [samples] must reach to count as the owner's. */
    fun thresholdFor(samples: Int): Float = thresholdFor(samples, base)

    /**
     * Learns the owner's voice from [clips] (16 kHz samples, one per sentence read). Returns how
     * closely each clip matched the voiceprint made from the others, on average (about 0.7 to 0.9
     * for one clear voice), or null when too few clips gave a voiceprint.
     */
    fun enroll(clips: List<FloatArray>): Float? {
        val s = speech.speaker ?: return null
        val prints = clips.mapNotNull { runCatching { s.embed(it) }.getOrNull() }
        if (prints.size < MIN_CLIPS) return null
        val mean = SpeakerId.mean(prints)
        // Each sentence against the voiceprint of the others: how the owner scores on this phone, in this room.
        val heldOut = prints.indices.map { i -> SpeakerId.similarity(SpeakerId.mean(prints.filterIndexed { j, _ -> j != i }), prints[i]) }
        val own = (heldOut.min() - OWNER_MARGIN).coerceIn(MIN_THRESHOLD, THRESHOLD)
        write(mean, own)
        print = mean
        base = own
        _enrolled.value = true
        settings.setOnlyMyVoice(true)
        Log.i(TAG, "Voice trained from %d clips; each against the rest %s; threshold %.2f".format(prints.size, heldOut.joinToString { "%.2f".format(it) }, own))
        return heldOut.average().toFloat()
    }

    fun forget() {
        file.delete()
        print = null
        _enrolled.value = false
        settings.setOnlyMyVoice(false)
    }

    /** The voiceprint and its threshold. A voiceprint from another model (a different size) is dropped. */
    private fun read(): Pair<FloatArray, Float>? = runCatching {
        if (!file.exists()) return null
        DataInputStream(file.inputStream().buffered()).use { d ->
            val n = d.readInt()
            if (n != DIM) return null
            FloatArray(n) { d.readFloat() } to d.readFloat()
        }
    }.getOrNull()

    private fun write(p: FloatArray, threshold: Float) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        DataOutputStream(tmp.outputStream().buffered()).use { d -> d.writeInt(p.size); p.forEach(d::writeFloat); d.writeFloat(threshold) }
        tmp.renameTo(file)
    }

    companion object {
        private const val TAG = "Sago"
        private const val FRAME_S = 0.032
        /**
         * At or above this the voice is the owner's. On recordings (VoiceIdBench: five people,
         * voiceprints from five 3.5 s pieces as in training) the owner scored 0.70 or more nine times
         * in ten on 1.5 to 3 s of speech, others 0.47 on average. In use it ran lower: the owner's
         * sentences agreed at 0.78 to 0.89 in training, but their questions scored 0.61 to 0.87, and
         * 0.48 to 0.52 over Sago's own voice, which 0.58 ignored. Sago's voice itself scored 0.08 to
         * 0.13. Ignoring the owner costs far more than now and then hearing someone else.
         */
        const val THRESHOLD = 0.45f
        /**
         * Lower still for an owner whose own sentences scored low against each other (a noisy room, a
         * quiet voice): their lowest held-out score less this margin (questions score about this much
         * below the training sentences), but never under [MIN_THRESHOLD].
         */
        const val OWNER_MARGIN = 0.3f
        const val MIN_THRESHOLD = 0.35f
        /** Speech over Sago's reply carries some of Sago's voice: the owner scored 0.48 to 0.52 there. */
        const val OVER_SAGO_EASING = 0.05f
        /** Under 1.5 s scores run closer together (owner from 0.48, others up to 0.79 at 1 s): lean further toward the owner. */
        const val SHORT_EASING = 0.06f
        /** WeSpeaker ResNet34's voiceprint size. */
        const val DIM = 256

        fun thresholdFor(samples: Int, base: Float = THRESHOLD): Float = if (samples < 16000 * 3 / 2) base - SHORT_EASING else base
        /** Under this much audio a voiceprint is too unsure to act on. */
        const val MIN_SAMPLES = 16000 * 8 / 10
        /** A stretch shorter than this (about a second) takes its neighbour's verdict. */
        const val MIN_SEGMENT_FRAMES = 31
        /** Frames of context kept around each stretch. */
        const val PAD = 3
        /** Pauses at least this long (about a quarter second) separate stretches. */
        const val GAP_FRAMES = 8
        const val MIN_CLIPS = 3

        /** [ownersPart] with the voiceprint comparison given: the development bench runs it on recordings. */
        fun keep(frames: List<FloatArray>, speech: BooleanArray, similarity: (FloatArray) -> Float?, threshold: (Int) -> Float = { thresholdFor(it) }, log: (String) -> Unit = {}): List<FloatArray>? {
            val t0 = System.nanoTime()
            val runs = segments(speech)
            val verdicts = runs.map { r ->
                if (r.last - r.first + 1 < MIN_SEGMENT_FRAMES) null
                else similarity(concat(frames.subList(maxOf(0, r.first - PAD), minOf(frames.size, r.last + 1 + PAD))))
            }
            val decided = decide(verdicts, runs, threshold) ?: run {
                // No stretch long enough on its own: judge the whole utterance.
                val samples = concat(frames)
                val whole = similarity(samples) ?: return null
                log("Voice check (utterance, %.1f s): %.2f".format(frames.size * FRAME_S, whole))
                return if (whole >= threshold(samples.size)) null else emptyList()
            }
            log("Voice check (%d stretches): %s (%.0f ms)".format(runs.size,
                verdicts.joinToString { it?.let { v -> "%.2f".format(v) } ?: "short" }, (System.nanoTime() - t0) / 1e6))
            if (decided.all { it }) return null
            if (decided.none { it }) return emptyList()
            return runs.zip(decided).filter { it.second }.flatMap { (r, _) -> frames.subList(maxOf(0, r.first - PAD), minOf(frames.size, r.last + 1 + PAD)) }
        }

        /** Runs of speech frames, joined across pauses shorter than [gap] frames. */
        fun segments(speech: BooleanArray, gap: Int = GAP_FRAMES): List<IntRange> {
            val out = ArrayList<IntRange>()
            var start = -1
            var lastSpeech = -1
            for (i in speech.indices) {
                if (!speech[i]) continue
                if (start >= 0 && i - lastSpeech > gap) {
                    out += start..lastSpeech
                    start = -1
                }
                if (start < 0) start = i
                lastSpeech = i
            }
            if (start >= 0) out += start..lastSpeech
            return out
        }

        /**
         * Owner or not per stretch from [similarities] (null for a stretch too short to judge): a
         * short one goes with the nearest judged one. Null when none could be judged.
         */
        fun decide(similarities: List<Float?>, runs: List<IntRange>, threshold: (Int) -> Float = { thresholdFor(it) }): List<Boolean>? {
            val judged = similarities.indices.filter { similarities[it] != null }
            if (judged.isEmpty()) return null
            return similarities.indices.map { i ->
                val j = judged.minByOrNull { k -> gapBetween(runs[i], runs[k]) }!!
                similarities[j]!! >= threshold((runs[j].last - runs[j].first + 1) * 512)
            }
        }

        private fun gapBetween(a: IntRange, b: IntRange): Int = when {
            a.last < b.first -> b.first - a.last
            b.last < a.first -> a.first - b.last
            else -> 0
        }

        fun concat(frames: List<FloatArray>): FloatArray {
            val out = FloatArray(frames.sumOf { it.size })
            var at = 0
            for (f in frames) { f.copyInto(out, at); at += f.size }
            return out
        }
    }
}
