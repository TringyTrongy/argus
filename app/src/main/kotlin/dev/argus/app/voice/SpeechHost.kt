package dev.argus.app.voice

import android.content.Context
import android.util.Log
import dev.argus.core.speech.MoonshineAsr
import dev.argus.core.speech.SherpaTts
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
 * Loads and keeps the speech models: Silero VAD, Moonshine Small (streaming ASR) and Kokoro TTS.
 * They live in the app's external files dir under speech/ and are pushed with adb during development.
 */
class SpeechHost(private val context: Context, private val scope: CoroutineScope) {

    private val thread = Executors.newSingleThreadExecutor { Thread(it, "argus-speech-load") }.asCoroutineDispatcher()

    private val _state = MutableStateFlow<SpeechState>(SpeechState.Unloaded)
    val state: StateFlow<SpeechState> = _state.asStateFlow()

    val dir: File get() = File(context.getExternalFilesDir(null), "speech")
    private val vadFile get() = File(dir, "silero_vad.onnx")
    private val kokoroDir get() = File(dir, KOKORO)
    private val moonshineDir get() = File(dir, "moonshine/${MoonshineAsr.Size.SMALL.label}")

    lateinit var vad: SileroVad
        private set
    lateinit var asr: MoonshineAsr
        private set
    lateinit var tts: SherpaTts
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
            if (!File(kokoroDir, "model.int8.onnx").exists()) add("$KOKORO/")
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
                tts = SherpaTts(SherpaTts.Kind.KOKORO, kokoroDir, speakerId = KOKORO_VOICE).also { it.load() }
                tts.synthesize("Ready.") // the first call allocates; pay for it now
                Log.i(TAG, "Speech models loaded in ${"%.1f".format((System.nanoTime() - t0) / 1e9)} s")
                _state.value = SpeechState.Ready
            } catch (t: Throwable) {
                Log.e(TAG, "Speech models failed to load", t)
                _state.value = SpeechState.Failed(t.message ?: t::class.simpleName.orEmpty())
            }
        }
    }

    companion object {
        const val KOKORO = "kokoro-int8-multi-lang-v1_0"
        /** af_heart. */
        const val KOKORO_VOICE = 3
        private const val TAG = "Argus"
    }
}
