package dev.sago.app.engine

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import dev.sago.app.settings.ModelChoice
import dev.sago.app.settings.Settings
import dev.sago.core.llm.ChatSpec
import dev.sago.core.llm.EngineSpec
import dev.sago.core.llm.Part
import dev.sago.core.llm.LiteRtLmEngine
import dev.sago.core.llm.LlmEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

sealed interface EngineState {
    data object Unloaded : EngineState
    /** No model file on the phone yet. [dir] is where it belongs. */
    data class MissingModel(val dir: String) : EngineState
    data class Loading(val model: String) : EngineState
    data class Ready(val model: String, val initSec: Double) : EngineState
    data class Failed(val model: String, val message: String) : EngineState
    /** Unloaded on purpose, e.g. while the phone is too hot. Loads again when the reason clears. */
    data class Paused(val reason: String) : EngineState
}

/**
 * Owns the one LiteRT-LM engine in the process. Every model call runs on a single dedicated thread,
 * so loading and inference never touch the main thread and never overlap.
 *
 * Model choice (measured on the OnePlus 15, research/bench-2026-10-12.md): E4B by default, with
 * speculative decoding (MTP) on; E2B while the phone is warm or memory is tight. Swaps happen only
 * between turns ([maybeSwap]).
 */
class EngineHost(private val context: Context, private val settings: Settings, private val scope: CoroutineScope) {

    private val thread = Executors.newSingleThreadExecutor { Thread(it, "sago-llm") }.asCoroutineDispatcher()
    private var engine: LlmEngine? = null

    /** Bumped on every successful load, so callers can tell their chats belong to an old engine. */
    @Volatile var generation = 0
        private set

    /** Set by the power policy and memory callbacks: run the lighter E2B for now. */
    @Volatile var preferLight = false

    /** The model file currently loaded, if any. */
    @Volatile private var loadedFile: File? = null

    private val _state = MutableStateFlow<EngineState>(EngineState.Unloaded)
    val state: StateFlow<EngineState> = _state.asStateFlow()

    val modelsDir: File get() = File(context.getExternalFilesDir(null), "models")

    init {
        // Switching models in settings reloads a loaded engine.
        scope.launch {
            settings.model.drop(1).collect {
                if (_state.value is EngineState.Ready || _state.value is EngineState.Failed) {
                    unload()
                    ensureLoaded()
                }
            }
        }
    }

    /** Speculative decoding (MTP); a development switch for comparing its output (see [reloadWith]). */
    @Volatile var speculative = true
        private set

    /** Development builds: reloads the model with MTP on or off. */
    fun reloadWith(speculative: Boolean) {
        if (this.speculative == speculative && _state.value is EngineState.Ready) return
        this.speculative = speculative
        unload()
        ensureLoaded()
    }

    /** Starts loading the model unless it is loaded or loading. Returns at once. */
    @Synchronized
    fun ensureLoaded() {
        val s = _state.value
        if (s is EngineState.Ready || s is EngineState.Loading) return
        val file = resolveModel()
        if (file == null) {
            _state.value = EngineState.MissingModel(modelsDir.absolutePath)
            return
        }
        val name = label(file)
        _state.value = EngineState.Loading(name)
        scope.launch(thread) {
            try {
                val e = LiteRtLmEngine(
                    EngineSpec(modelFile = file, cacheDir = File(context.cacheDir, "litertlm"), speculativeDecoding = speculative),
                )
                val sec = e.load()
                // The first turn on a fresh engine compiles GPU kernels (about 1.4 s on the OnePlus 15);
                // pay for it here so the user's first question is as fast as any other.
                runCatching { e.newChat(ChatSpec(maxOutputTokens = 1)).use { it.send(listOf(Part.Text("Hi"))) } }
                if (_state.value != EngineState.Loading(name)) {
                    // Unloaded while loading.
                    e.close()
                    return@launch
                }
                engine = e
                loadedFile = file
                generation++
                _state.value = EngineState.Ready(name, sec)
                Log.i(TAG, "Loaded $name in ${"%.1f".format(sec)} s")
            } catch (t: Throwable) {
                Log.e(TAG, "Model load failed", t)
                _state.value = EngineState.Failed(name, t.message ?: t::class.simpleName.orEmpty())
            }
        }
    }

    /** Runs [block] on the engine thread with the loaded engine. */
    suspend fun <T> run(block: (LlmEngine) -> T): T = withContext(thread) {
        block(checkNotNull(engine) { "Model is not loaded" })
    }

    /** Frees the model. A later [ensureLoaded] queues behind the close on the engine thread. */
    /** Unloads and records why; [ensureLoaded] brings it back. */
    @Synchronized
    fun pause(reason: String) {
        unload()
        _state.value = EngineState.Paused(reason)
    }

    @Synchronized
    fun unload() {
        _state.value = EngineState.Unloaded
        scope.launch(thread) {
            engine?.close()
            engine = null
            loadedFile = null
        }
    }

    /**
     * Loads the other model when the preferred one has changed (heat, memory, settings). Call only
     * when no turn is running; a chat holds the old engine until its next turn.
     */
    @Synchronized
    fun maybeSwap() {
        if (_state.value !is EngineState.Ready) return
        val want = resolveModel() ?: return
        if (want == loadedFile) return
        Log.i(TAG, "Switching model to ${label(want)}")
        unload()
        ensureLoaded()
    }

    /** The model file to load for the current setting, or null when none is on the phone. */
    fun resolveModel(): File? {
        val e2b = File(modelsDir, E2B_FILE).takeIf { it.exists() }
        val e4b = File(modelsDir, E4B_FILE).takeIf { it.exists() }
        return when (settings.model.value) {
            ModelChoice.E2B -> e2b
            ModelChoice.E4B -> e4b
            ModelChoice.AUTO -> {
                if (e4b == null || e2b == null) return e4b ?: e2b
                val mem = memory()
                // Room for E4B means its file plus working memory, counting what the loaded model already holds.
                val room = mem.availMem + (loadedFile?.length() ?: 0L)
                val why = when {
                    preferLight -> "the phone is warm or short of memory"
                    mem.totalMem < 12e9 -> "the phone has under 12 GB of RAM"
                    room < e4b.length() + HEADROOM_BYTES -> "only %.1f GB is free".format(room / 1e9)
                    else -> null
                }
                if (why != null && loadedFile != e2b) Log.i(TAG, "Choosing E2B: $why")
                if (why != null) e2b else e4b
            }
        }
    }

    private fun memory() = ActivityManager.MemoryInfo().also {
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
    }

    companion object {
        const val E2B_FILE = "gemma-4-E2B-it.litertlm"
        const val E4B_FILE = "gemma-4-E4B-it.litertlm"
        /** Working memory beyond the weights: KV cache, GPU buffers, vision encoder. */
        private const val HEADROOM_BYTES = 1_500_000_000L
        private const val TAG = "Sago"

        fun label(file: File) = when (file.name) {
            E4B_FILE -> "Gemma 4 E4B"
            E2B_FILE -> "Gemma 4 E2B"
            else -> file.nameWithoutExtension
        }
    }
}
