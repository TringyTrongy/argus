package dev.argus.app.voice

import android.content.Context
import android.util.Log
import dev.argus.core.speech.MoonshineAsr
import dev.argus.core.speech.SherpaTts
import dev.argus.core.speech.SpeechSynth
import dev.argus.core.speech.SystemTts
import java.util.Locale
import dev.argus.core.speech.SileroVad
import dev.argus.app.net.NetworkTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors

sealed interface SpeechState {
    data object Unloaded : SpeechState
    /** Files that must be pushed to the phone before voice works. */
    data class Missing(val dir: String, val what: List<String>) : SpeechState
    data object Loading : SpeechState
    data object Ready : SpeechState
    data class Failed(val message: String) : SpeechState
}

/**
 * Loads and keeps the speech models: Silero VAD, Moonshine Small (streaming ASR) and the voice.
 * The voice is Android's own TTS when an offline voice is installed (first audio ~50 ms on the
 * OnePlus 15), otherwise the bundled sherpa Pocket voice (~0.3 s); Kokoro measured slower than real
 * time there (research/bench-2026-10-12.md). Model files live under speech/ and are pushed with adb
 * during development.
 */
class SpeechHost(private val context: Context, private val scope: CoroutineScope) {

    private val thread = Executors.newSingleThreadExecutor { Thread(it, "argus-speech-load") }.asCoroutineDispatcher()

    private val _state = MutableStateFlow<SpeechState>(SpeechState.Unloaded)
    val state: StateFlow<SpeechState> = _state.asStateFlow()

    val dir: File get() = File(context.getExternalFilesDir(null), "speech")
    private val vadFile get() = File(dir, "silero_vad.onnx")
    private val pocketDir get() = File(dir, POCKET)
    private val moonshineDir get() = File(dir, "moonshine/${MoonshineAsr.Size.SMALL.label}")

    lateinit var vad: SileroVad
        private set
    lateinit var asr: MoonshineAsr
        private set
    lateinit var tts: SpeechSynth
        private set
    /** The voice's output sample rate, learned from its first synthesis. */
    @Volatile var ttsRate = 24000
        private set
    /** Which voice is speaking, for logs and settings. */
    @Volatile var voiceLabel: String = ""
        private set

    /**
     * Downloads Moonshine (the one speech model that can come straight from its CDN), counted by the
     * network tracker so the lamp shows it. Then loads everything.
     */
    suspend fun downloadAsr(network: NetworkTracker, onProgress: (Float) -> Unit) {
        network.track {
            withContext(Dispatchers.IO) {
                MoonshineAsr(MoonshineAsr.Size.SMALL, moonshineDir).use { it.download(onProgress) }
            }
        }
        _state.value = SpeechState.Unloaded
        ensureLoaded()
    }

    @Synchronized
    fun ensureLoaded() {
        val s = _state.value
        if (s is SpeechState.Ready || s is SpeechState.Loading) return
        val asrCandidate = MoonshineAsr(MoonshineAsr.Size.SMALL, moonshineDir)
        val missing = buildList {
            if (!vadFile.exists()) add("silero_vad.onnx")
            if (!asrCandidate.isModelPresent()) add("moonshine/${MoonshineAsr.Size.SMALL.label}/")
        }
        if (missing.isNotEmpty()) {
            asrCandidate.close()
            _state.value = SpeechState.Missing(dir.absolutePath, missing)
            return
        }
        _state.value = SpeechState.Loading
        scope.launch(thread) {
            try {
                val t0 = System.nanoTime()
                vad = SileroVad(vadFile)
                asrCandidate.load()
                asr = asrCandidate
                val voice = loadVoice()
                if (voice == null) {
                    _state.value = SpeechState.Missing(dir.absolutePath, listOf("$POCKET/ (no offline system voice is installed)"))
                    return@launch
                }
                tts = voice
                // The first call allocates; pay for it now, and learn the output rate.
                tts.synthesize("Ready.") { _, rate -> ttsRate = rate }
                Log.i(TAG, "Speech ready in ${"%.1f".format((System.nanoTime() - t0) / 1e9)} s; voice $voiceLabel at $ttsRate Hz")
                _state.value = SpeechState.Ready
            } catch (t: Throwable) {
                Log.e(TAG, "Speech models failed to load", t)
                _state.value = SpeechState.Failed(t.message ?: t::class.simpleName.orEmpty())
            }
        }
    }

    /**
     * Wakes Android's TTS engine while the user is still talking. It runs in another process that
     * goes cold when idle: on the OnePlus 15 the first answer after half an hour idle reached the
     * speaker 2.9 s after the user stopped, against 1.1 s when warm. Bundled voices stay warm.
     */
    fun warmUp() {
        val system = (if (_state.value is SpeechState.Ready) tts else null) as? SystemTts ?: return
        scope.launch(thread) { runCatching { system.synthesize("Okay.") } }
    }

    /** Android's TTS with an installed offline voice, else bundled Pocket, else null. */
    private fun loadVoice(): SpeechSynth? {
        val locale = Locale.getDefault().takeIf { it.language == "en" } ?: Locale.US
        val system = SystemTts(context, locale, stream = true)
        val ok = runCatching { system.load(); system.useOfflineVoice() }.getOrDefault(false)
        if (ok) {
            voiceLabel = "Android TTS (${system.voiceName})"
            return system
        }
        system.close()
        if (!File(pocketDir, "lm_main.int8.onnx").exists()) return null
        voiceLabel = "Pocket (bundled)"
        return SherpaTts(SherpaTts.Kind.POCKET, pocketDir).also { it.load() }
    }

    companion object {
        const val POCKET = "sherpa-onnx-pocket-tts-int8-2026-01-26"
        private const val TAG = "Argus"
    }
}
