package dev.sago.app.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import dev.sago.core.audio.Wav
import dev.sago.core.speech.SpeakerId
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Development builds: how far apart voiceprints of different voices land, using the phone's own
 * offline TTS voices as speakers (no recordings of anyone). Each voice is "trained" on three
 * sentences and tested on a fourth cut to several lengths, against itself and every other voice.
 * Synthetic voices from one engine sound more alike than people do, so this errs on the strict side.
 */
object VoiceIdBench {
    private const val TAG = "Sago"
    private val TRAIN = listOf(
        "Hey Sago, what's the weather going to be like tomorrow?",
        "Open YouTube and find me something relaxing to listen to.",
        "The quick brown fox jumps over the lazy dog by the river.",
    )
    private const val TEST = "How many grams of sugar are there in one teaspoon, and how many in a tablespoon?"
    private val LENGTHS_S = listOf(0.6, 1.0, 2.0, 3.5)

    /** Blocking; run off the main thread. */
    fun run(context: Context, speaker: SpeakerId) {
        val ready = CountDownLatch(1)
        var ok = false
        val tts = TextToSpeech(context) { status -> ok = status == TextToSpeech.SUCCESS; ready.countDown() }
        ready.await(10, TimeUnit.SECONDS)
        if (!ok) { Log.w(TAG, "Voice ID bench: no TTS"); return }
        try {
            val voices = tts.voices.orEmpty()
                .filter { it.locale.language == "en" && !it.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features && !it.name.endsWith("-language") }
                .sortedBy { it.name }.take(8)
            Log.i(TAG, "Voice ID bench: ${voices.size} voices: ${voices.joinToString { it.name }}")
            val dir = File(context.cacheDir, "voiceid-bench").apply { mkdirs() }
            fun say(voice: android.speech.tts.Voice, text: String, name: String): FloatArray? {
                val out = File(dir, "$name.wav")
                val done = CountDownLatch(1)
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) = Unit
                    override fun onDone(id: String?) = done.countDown()
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) = done.countDown()
                })
                tts.voice = voice
                tts.synthesizeToFile(text, null, out, name)
                done.await(20, TimeUnit.SECONDS)
                return runCatching { trim(Wav.read(out).resampled(16000).samples) }.getOrNull().also { out.delete() }
            }
            data class V(val name: String, val print: FloatArray, val test: FloatArray)
            val vs = voices.mapIndexedNotNull { i, v ->
                val train = TRAIN.mapIndexedNotNull { j, t -> say(v, t, "v${i}t$j")?.let { speaker.embed(it) } }
                val test = say(v, TEST, "v${i}x") ?: return@mapIndexedNotNull null
                if (train.size < 3) null else V(v.name, SpeakerId.mean(train), test)
            }
            for (a in vs) {
                val e = speaker.embed(a.test) ?: continue
                Log.i(TAG, "Voice ID bench %s (test %.1f s): %s".format(a.name, a.test.size / 16000.0, vs.joinToString(" ") { b -> "%.2f".format(SpeakerId.similarity(b.print, e)) }))
            }
            for (len in LENGTHS_S) {
                val same = ArrayList<Float>()
                val other = ArrayList<Float>()
                var ms = 0.0
                for (a in vs) {
                    val clip = a.test.copyOf(minOf(a.test.size, (len * 16000).toInt()))
                    val t0 = System.nanoTime()
                    val e = speaker.embed(clip) ?: continue
                    ms += (System.nanoTime() - t0) / 1e6
                    for (b in vs) (if (a === b) same else other) += SpeakerId.similarity(b.print, e)
                }
                Log.i(TAG, "Voice ID bench %.1f s: same voice min %.2f mean %.2f; other voices max %.2f mean %.2f; %.0f ms per voiceprint".format(
                    len, same.minOrNull() ?: Float.NaN, same.average(), other.maxOrNull() ?: Float.NaN, other.average(), ms / vs.size.coerceAtLeast(1)))
            }
        } finally {
            tts.shutdown()
        }
    }

    /**
     * The same on recordings of real people: each WAV in [dir] is one speaker, "trained" on three
     * pieces of its first half and tested on its second half.
     */
    /**
     * The whole "only my voice" path on recordings: [owner] trained as in the app, then questions
     * made of the owner, [other], or both with pauses between, cut into frames and VAD-marked as the
     * voice loop does, filtered by [VoiceId.keep] and transcribed by Parakeet before and after.
     */
    fun runMixed(dir: File, speech: SpeechHost, owner: String = "bria", other: String = "gigaspeech1") {
        val speaker = speech.speaker ?: return
        val a = trim(Wav.read(File(dir, "$owner.wav")).resampled(16000).samples)
        val b = trim(Wav.read(File(dir, "$other.wav")).resampled(16000).samples)
        val print = SpeakerId.mean((0 until 5).mapNotNull { k -> speaker.embed(a.copyOfRange(k * 56000, (k + 1) * 56000)) })
        val gap = FloatArray(8000)
        fun s(x: FloatArray, from: Double, to: Double) = x.copyOfRange((from * 16000).toInt(), (to * 16000).toInt())
        val cases = listOf(
            "owner only" to listOf(s(a, 20.0, 23.5)),
            "other only" to listOf(s(b, 0.0, 3.5)),
            "owner, other, owner" to listOf(s(a, 20.0, 23.5), gap, s(b, 0.0, 3.5), gap, s(a, 24.0, 27.0)),
            "other, then owner" to listOf(s(b, 4.0, 7.0), gap, s(a, 28.0, 31.0)),
        )
        val vad = dev.sago.core.speech.SileroVad(File(speech.dir, "silero_vad.onnx"))
        try {
            for ((name, parts) in cases) {
                val all = VoiceId.concat(parts.map { it })
                val frames = (0 until all.size / 512).map { all.copyOfRange(it * 512, (it + 1) * 512) }
                vad.reset()
                val flags = BooleanArray(frames.size) { vad.probability(frames[it]) > 0.5f }
                val kept = VoiceId.keep(frames, flags, similarity = { x -> if (x.size < VoiceId.MIN_SAMPLES) null else speaker.embed(x)?.let { SpeakerId.similarity(print, it) } }, log = { Log.i(TAG, it) })
                val before = speech.finalTranscript(frames, "")
                val after = when {
                    kept == null -> "(all the owner's: unchanged)"
                    kept.isEmpty() -> "(none the owner's: ignored)"
                    else -> speech.finalTranscript(kept, "")
                }
                Log.i(TAG, "Voice ID bench mixed, $name: heard \"$before\" -> \"$after\"")
            }
        } finally {
            vad.close()
        }
    }

    fun runFiles(dir: File, speaker: SpeakerId) {
        // Stability: the same audio twice, a frame longer, and longer still, should all point the same way.
        dir.listFiles { f -> f.extension == "wav" }.orEmpty().sorted().firstOrNull { it.length() > 1_000_000 }?.let { f ->
            val s = trim(Wav.read(f).resampled(16000).samples)
            val base = speaker.embed(s.copyOfRange(0, 48000))!!
            val again = speaker.embed(s.copyOfRange(0, 48000))!!
            val lens = listOf(48512, 40000, 32000, 56000, 64000, 80000, 96000)
            Log.i(TAG, "Voice ID bench stability (%s, dim %d): again %.3f; %s".format(f.name, base.size, SpeakerId.similarity(base, again),
                lens.joinToString { n -> "%.1f s %.2f".format(n / 16000.0, SpeakerId.similarity(base, speaker.embed(s.copyOfRange(0, n))!!)) }))
        }
        runMatched(dir, speaker)
        runHalves(dir, speaker)
    }

    /**
     * As the app uses it: voiceprints from five 3.5 s pieces (the training sentences) of each speaker
     * with 20 s or more; tested on 1 to 3 s pieces of everyone's other speech.
     */
    private fun runMatched(dir: File, speaker: SpeakerId) {
        val all = dir.listFiles { f -> f.extension == "wav" }.orEmpty().sorted().associate { f -> f.nameWithoutExtension to trim(Wav.read(f).resampled(16000).samples) }
        val train = 5 * 56000
        val enrolled = all.filter { it.value.size >= 20 * 16000 }.mapValues { (_, s) -> SpeakerId.mean((0 until 5).mapNotNull { k -> speaker.embed(s.copyOfRange(k * 56000, (k + 1) * 56000)) }) }
        Log.i(TAG, "Voice ID bench (matched): enrolled ${enrolled.keys}, tested ${all.keys}")
        for (len in listOf(1.0, 1.5, 2.0, 3.0)) {
            val n = (len * 16000).toInt()
            val genuine = ArrayList<Float>()
            val impostor = ArrayList<Float>()
            for ((name, s) in all) {
                val from = if (name in enrolled) train else 0
                var at = from
                var count = 0
                while (at + n <= s.size && count < 8) {
                    val e = speaker.embed(s.copyOfRange(at, at + n))
                    if (e != null) for ((who, print) in enrolled) (if (who == name) genuine else impostor) += SpeakerId.similarity(print, e)
                    at += n
                    count++
                }
            }
            val g = genuine.sorted()
            val i = impostor.sorted()
            Log.i(TAG, "Voice ID bench %.1f s (matched): owner %d clips min %.2f p10 %.2f mean %.2f; others %d clips max %.2f p90 %.2f mean %.2f".format(
                len, g.size, g.firstOrNull() ?: Float.NaN, g.getOrNull(g.size / 10) ?: Float.NaN, g.average(),
                i.size, i.lastOrNull() ?: Float.NaN, i.getOrNull(i.size * 9 / 10) ?: Float.NaN, i.average()))
        }
    }

    private fun runHalves(dir: File, speaker: SpeakerId) {
        data class V(val name: String, val print: FloatArray, val test: FloatArray)
        val vs = dir.listFiles { f -> f.extension == "wav" }.orEmpty().sorted().mapNotNull { f ->
            val s = trim(Wav.read(f).resampled(16000).samples)
            val half = s.size / 2
            val third = half / 3
            val prints = (0 until 3).mapNotNull { k -> speaker.embed(s.copyOfRange(k * third, (k + 1) * third)) }
            if (prints.size < 3) null else V(f.nameWithoutExtension, SpeakerId.mean(prints), s.copyOfRange(half, s.size))
        }
        Log.i(TAG, "Voice ID bench (recordings): ${vs.joinToString { "${it.name} %.1f s".format(it.test.size / 8000.0) }}")
        for (len in LENGTHS_S) {
            val same = ArrayList<Float>()
            val other = ArrayList<Float>()
            for (a in vs) {
                val e = speaker.embed(a.test.copyOf(minOf(a.test.size, (len * 16000).toInt()))) ?: continue
                Log.i(TAG, "Voice ID bench %.1f s %s: %s".format(len, a.name, vs.joinToString(" ") { b -> "%.2f".format(SpeakerId.similarity(b.print, e)) }))
                for (b in vs) (if (a === b) same else other) += SpeakerId.similarity(b.print, e)
            }
            Log.i(TAG, "Voice ID bench %.1f s (recordings): same voice min %.2f mean %.2f; other voices max %.2f mean %.2f".format(
                len, same.minOrNull() ?: Float.NaN, same.average(), other.maxOrNull() ?: Float.NaN, other.average()))
        }
    }

    /** Drops leading and trailing near-silence. */
    private fun trim(s: FloatArray): FloatArray {
        val loud = s.indices.filter { kotlin.math.abs(s[it]) > 0.01f }
        if (loud.isEmpty()) return s
        return s.copyOfRange(loud.first(), loud.last() + 1)
    }
}
