package dev.sago.core.speech

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * NVIDIA Parakeet Unified EN 0.6B (int8, sherpa-onnx's export of nvidia/parakeet-unified-en-0.6b),
 * the model the owner's desktop dictation app uses. Run once on a finished utterance it gives the
 * final transcript, with punctuation; Moonshine stays the live, streaming recogniser.
 *
 * [dir] holds encoder.int8.onnx, decoder.int8.onnx, joiner.int8.onnx and tokens.txt.
 */
class ParakeetAsr(private val dir: File, private val threads: Int = 4) : AutoCloseable {

    private var recognizer: OfflineRecognizer? = null

    fun isPresent(): Boolean = FILES.all { File(dir, it).exists() }

    /** Returns load seconds. Blocking; call off the main thread. */
    fun load(): Double {
        val t0 = System.nanoTime()
        recognizer = OfflineRecognizer(
            config = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(encoder = path(ENCODER), decoder = path(DECODER), joiner = path(JOINER)),
                    tokens = path(TOKENS),
                    numThreads = threads,
                    provider = "cpu",
                    modelType = "nemo_transducer",
                ),
            ),
        )
        return (System.nanoTime() - t0) / 1e9
    }

    /** The transcript of 16 kHz mono [samples]. One utterance at a time. */
    @Synchronized
    fun transcribe(samples: FloatArray, sampleRate: Int = 16000): String {
        val r = recognizer ?: error("Parakeet isn't loaded")
        val stream = r.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            r.decode(stream)
            return r.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    override fun close() {
        recognizer?.release()
        recognizer = null
    }

    private fun path(name: String) = File(dir, name).absolutePath

    companion object {
        const val ENCODER = "encoder.int8.onnx"
        const val DECODER = "decoder.int8.onnx"
        const val JOINER = "joiner.int8.onnx"
        const val TOKENS = "tokens.txt"
        val FILES = listOf(ENCODER, DECODER, JOINER, TOKENS)
    }
}

/**
 * The same model in sherpa-onnx's buffered streaming export, as Handy runs it live: every chunk
 * re-encodes the last few seconds. Here only to measure whether the phone keeps up.
 */
class ParakeetStreamingAsr(private val dir: File, private val threads: Int = 4) : AutoCloseable {

    private var recognizer: OnlineRecognizer? = null

    fun isPresent(): Boolean = ParakeetAsr.FILES.all { File(dir, it).exists() }

    fun load(): Double {
        val t0 = System.nanoTime()
        recognizer = OnlineRecognizer(
            config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 128),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = File(dir, ParakeetAsr.ENCODER).absolutePath,
                        decoder = File(dir, ParakeetAsr.DECODER).absolutePath,
                        joiner = File(dir, ParakeetAsr.JOINER).absolutePath,
                    ),
                    tokens = File(dir, ParakeetAsr.TOKENS).absolutePath,
                    numThreads = threads,
                    provider = "cpu",
                ),
                decodingMethod = "greedy_search",
            ),
        )
        return (System.nanoTime() - t0) / 1e9
    }

    /** Text, decoding time in ms. Feeds [samples] in 100 ms pieces as a microphone would, decoding as it goes. */
    fun simulate(samples: FloatArray, sampleRate: Int = 16000): Pair<String, Double> {
        val r = recognizer ?: error("Parakeet streaming isn't loaded")
        val stream = r.createStream("")
        try {
            val t0 = System.nanoTime()
            val piece = sampleRate / 10
            var i = 0
            while (i < samples.size) {
                val end = minOf(i + piece, samples.size)
                stream.acceptWaveform(samples.copyOfRange(i, end), sampleRate)
                while (r.isReady(stream)) r.decode(stream)
                i = end
            }
            stream.inputFinished()
            while (r.isReady(stream)) r.decode(stream)
            return r.getResult(stream).text.trim() to (System.nanoTime() - t0) / 1e6
        } finally {
            stream.release()
        }
    }

    override fun close() {
        recognizer?.release()
        recognizer = null
    }
}
