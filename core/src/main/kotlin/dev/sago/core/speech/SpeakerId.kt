package dev.sago.core.speech

import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import kotlin.math.sqrt

/**
 * Voiceprints: WeSpeaker's ResNet34 (trained on VoxCeleb, English; sherpa-onnx's export) turns a
 * stretch of speech into an embedding, and two embeddings of the same voice point the same way.
 * This is how Sago tells its owner's voice from everyone else's.
 */
class SpeakerId(private val model: File, private val threads: Int = 4) : AutoCloseable {

    private var extractor: SpeakerEmbeddingExtractor? = null

    fun isPresent(): Boolean = model.exists()

    /** Returns load seconds. Blocking; call off the main thread. */
    fun load(): Double {
        val t0 = System.nanoTime()
        extractor = SpeakerEmbeddingExtractor(config = SpeakerEmbeddingExtractorConfig(model = model.absolutePath, numThreads = threads, debug = false, provider = "cpu"))
        return (System.nanoTime() - t0) / 1e9
    }

    /** The unit-length voiceprint of 16 kHz mono [samples], or null if there is too little audio for one. */
    @Synchronized
    fun embed(samples: FloatArray, sampleRate: Int = 16000): FloatArray? {
        val e = extractor ?: error("Speaker model isn't loaded")
        val stream = e.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            stream.inputFinished()
            if (!e.isReady(stream)) return null
            return unit(e.compute(stream))
        } finally {
            stream.release()
        }
    }

    override fun close() {
        extractor?.release()
        extractor = null
    }

    companion object {
        /** Cosine similarity of two unit-length voiceprints: about 1 for the same voice, near 0 for different ones. */
        fun similarity(a: FloatArray, b: FloatArray): Float {
            var dot = 0f
            for (i in a.indices) dot += a[i] * b[i]
            return dot
        }

        fun unit(v: FloatArray): FloatArray {
            var n = 0f
            for (x in v) n += x * x
            val len = sqrt(n).takeIf { it > 0f } ?: return v
            return FloatArray(v.size) { v[it] / len }
        }

        /** The mean direction of several voiceprints, unit length. */
        fun mean(prints: List<FloatArray>): FloatArray {
            val sum = FloatArray(prints.first().size)
            for (p in prints) for (i in p.indices) sum[i] += p[i]
            return unit(sum)
        }
    }
}
