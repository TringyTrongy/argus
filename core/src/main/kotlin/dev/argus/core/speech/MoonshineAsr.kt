package dev.argus.core.speech

import ai.moonshine.voice.AssetDownloader
import ai.moonshine.voice.JNI
import ai.moonshine.voice.ModelSpec
import ai.moonshine.voice.Transcriber
import ai.moonshine.voice.TranscriptEvent
import ai.moonshine.voice.TranscriptEventListener
import dev.argus.core.audio.Pcm
import java.io.File
import java.util.concurrent.TimeUnit

/** Moonshine v2 streaming ASR (English). Model files live in [modelDir]. */
class MoonshineAsr(val size: Size, private val modelDir: File) : AutoCloseable {

    enum class Size(val arch: Int, val label: String) {
        TINY(JNI.MOONSHINE_MODEL_ARCH_TINY_STREAMING, "tiny-streaming"),
        SMALL(JNI.MOONSHINE_MODEL_ARCH_SMALL_STREAMING, "small-streaming"),
        MEDIUM(JNI.MOONSHINE_MODEL_ARCH_MEDIUM_STREAMING, "medium-streaming"),
    }

    private val transcriber = Transcriber()

    /** Downloads the model files once (network) if missing. Blocking; call off the main thread. */
    fun ensureModel(onProgress: (String) -> Unit = {}) {
        val spec = ModelSpec.stt("en", size.arch, false)
        val downloader = AssetDownloader()
        if (!downloader.isModelPresent(modelDir, spec)) {
            downloader.ensureModelPresent(modelDir, spec) { path, index, total, done, bytes ->
                onProgress("$path ${index + 1}/$total ${done / 1_000_000}/${bytes / 1_000_000} MB")
            }
        }
    }

    /** Returns load seconds. */
    fun load(): Double {
        val t0 = System.nanoTime()
        transcriber.loadFromFiles(modelDir.absolutePath, size.arch)
        return (System.nanoTime() - t0) / 1e9
    }

    data class Result(
        val text: String,
        /** From the last audio sample handed over to the final transcript. */
        val finalLatencyMs: Double,
        /** Moonshine's own per-line latency for the last line, when reported. */
        val engineLatencyMs: Int?,
        val audioSeconds: Double,
        val wallSeconds: Double,
    )

    /**
     * Feeds [pcm] in [chunkMs] chunks. With [realtime], chunks are paced like a live microphone,
     * so the measured finalisation latency matches what a user would wait for.
     */
    fun transcribe(pcm: Pcm, chunkMs: Int = 80, realtime: Boolean = true): Result {
        val audio = pcm.resampled(16000)
        val lines = sortedMapOf<Long, String>()
        val stream = transcriber.createStream()
        var lastLatency: Int? = null
        val listener = java.util.function.Consumer<TranscriptEvent> { ev ->
            ev.accept(object : TranscriptEventListener() {
                override fun onLineTextChanged(e: TranscriptEvent.LineTextChanged) {
                    if (e.streamHandle == stream) synchronized(lines) { lines[e.line.id] = e.line.text }
                }
                override fun onLineCompleted(e: TranscriptEvent.LineCompleted) {
                    if (e.streamHandle == stream) synchronized(lines) {
                        lines[e.line.id] = e.line.text
                        lastLatency = e.line.lastTranscriptionLatencyMs
                    }
                }
            })
        }
        transcriber.addListener(listener)
        try {
            val t0 = System.nanoTime()
            transcriber.startStream(stream)
            val chunk = audio.sampleRate * chunkMs / 1000
            var i = 0
            while (i < audio.samples.size) {
                val end = minOf(i + chunk, audio.samples.size)
                transcriber.addAudioToStream(stream, audio.samples.copyOfRange(i, end), audio.sampleRate)
                i = end
                if (realtime) {
                    val due = t0 + (i.toLong() * 1_000_000_000L / audio.sampleRate)
                    val wait = due - System.nanoTime()
                    if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
                }
            }
            val lastAudio = System.nanoTime()
            // stopStream flushes the open line and emits LineCompleted for it.
            transcriber.stopStream(stream)
            val finished = System.nanoTime()
            val text = synchronized(lines) { lines.values.joinToString(" ") { it.trim() }.trim() }
            return Result(text, (finished - lastAudio) / 1e6, lastLatency, audio.seconds, (finished - t0) / 1e9)
        } finally {
            transcriber.removeListener(listener)
            transcriber.freeStream(stream)
        }
    }

    override fun close() = transcriber.close()
}
