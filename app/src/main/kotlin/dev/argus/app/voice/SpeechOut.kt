package dev.argus.app.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import dev.argus.core.audio.Pcm
import dev.argus.core.speech.SpeechSynth
import java.util.concurrent.LinkedBlockingQueue
import kotlin.math.sqrt

/**
 * Speaks chunks in order: synthesis on its own thread, streamed into one AudioTrack. Knows how much
 * of the reply has actually been heard, so a barge-in can mark the answer at the right word.
 */
class SpeechOut(
    private val tts: SpeechSynth,
    /** The voice's output rate; chunks at another rate are resampled to it. */
    private val rate: Int,
    attributes: AudioAttributes,
    private val onFirstAudio: () -> Unit,
    private val onFinished: () -> Unit,
) {
    private sealed interface Item
    private data class Say(val chunk: SpeechChunker.Chunk) : Item
    private data object End : Item

    /** Frames [frameStart, frameEnd) of the track carry reply characters [charStart, charEnd). */
    private class Segment(val charStart: Int, val charEnd: Int, val frameStart: Long) {
        @Volatile var frameEnd = frameStart
        /** Loudness per 20 ms, filled as audio is written. Guarded by [segments]. */
        val envelope = ArrayList<Float>()
    }

    private val queue = LinkedBlockingQueue<Item>()
    private val segments = mutableListOf<Segment>()
    @Volatile private var stopped = false
    @Volatile private var written = 0L
    private var firstAudio = false

    private val track: AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(attributes)
        .setAudioFormat(
            AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
        )
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT) * 2)
        .build()

    private val worker = Thread({ run() }, "argus-tts").apply { start() }

    fun say(chunk: SpeechChunker.Chunk) {
        if (!stopped) queue.put(Say(chunk))
    }

    /** No more chunks are coming; [onFinished] fires once everything queued has been heard. */
    fun endOfText() = queue.put(End)

    /** Stops at once. Returns how many characters of the reply had been spoken. */
    fun stop(): Int {
        val spoken = spokenChars()
        stopped = true
        tts.cancel()
        queue.clear()
        queue.put(End)
        runCatching {
            track.pause()
            track.flush()
        }
        return spoken
    }

    /** 0..1 loudness of what is playing now, for the grille. Any thread. */
    fun level(): Float {
        val head = runCatching { track.playbackHeadPosition.toLong() }.getOrDefault(0L)
        val seg = synchronized(segments) { segments.lastOrNull { head >= it.frameStart && head < it.frameEnd } } ?: return 0f
        val i = ((head - seg.frameStart) / ENVELOPE_FRAMES(rate)).toInt()
        return synchronized(segments) { seg.envelope.getOrElse(i) { 0f } }
    }

    private fun spokenChars(): Int {
        val head = runCatching { track.playbackHeadPosition.toLong() }.getOrDefault(0L)
        val seg = synchronized(segments) {
            segments.lastOrNull { head >= it.frameStart } ?: return 0
        }
        if (head >= seg.frameEnd) return seg.charEnd
        val f = (head - seg.frameStart).toDouble() / (seg.frameEnd - seg.frameStart).coerceAtLeast(1)
        return seg.charStart + ((seg.charEnd - seg.charStart) * f).toInt()
    }

    private fun run() {
        try {
            track.play()
            while (true) {
                when (val item = queue.take()) {
                    End -> {
                        // Let the tail play out, then report.
                        while (!stopped && track.playbackHeadPosition < written) Thread.sleep(20)
                        if (!stopped) onFinished()
                        return
                    }
                    is Say -> speak(item.chunk)
                }
                if (stopped) {
                    while (queue.poll() != null) Unit
                }
            }
        } catch (t: Throwable) {
            Log.e("Argus", "Speech output failed", t)
            if (!stopped) onFinished()
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    private fun speak(chunk: SpeechChunker.Chunk) {
        if (stopped) return
        val seg = Segment(chunk.start, chunk.end, written)
        tts.synthesize(chunk.text) { raw, rawRate ->
            if (stopped) return@synthesize
            val samples = if (rawRate == rate) raw else Pcm(raw, rawRate).resampled(rate).samples
            // Loudness per 20 ms window, for the grille.
            val w = ENVELOPE_FRAMES(rate).toInt()
            val env = ArrayList<Float>()
            var i = 0
            while (i < samples.size) {
                val end = minOf(i + w, samples.size)
                var sum = 0.0
                for (j in i until end) sum += samples[j] * samples[j]
                env += (sqrt(sum / (end - i)) * 4).toFloat().coerceIn(0f, 1f)
                i = end
            }
            synchronized(segments) {
                if (segments.lastOrNull() !== seg) segments += seg
                seg.envelope += env
            }
            var off = 0
            while (off < samples.size && !stopped) {
                val n = track.write(samples, off, samples.size - off, AudioTrack.WRITE_BLOCKING)
                if (n <= 0) break
                if (!firstAudio) {
                    firstAudio = true
                    onFirstAudio()
                }
                off += n
                written += n
                seg.frameEnd = written
            }
        }
    }

    private companion object {
        fun ENVELOPE_FRAMES(rate: Int): Long = rate / 50L
    }
}
