package dev.argus.app.engine

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import dev.argus.app.settings.ModelChoice
import dev.argus.app.settings.Settings
import dev.argus.core.llm.EngineSpec
import dev.argus.core.llm.LiteRtLmEngine
import dev.argus.core.llm.LlmEngine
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
 */
class EngineHost(private val context: Context, private val settings: Settings, private val scope: CoroutineScope) {

    private val thread = Executors.newSingleThreadExecutor { Thread(it, "argus-llm") }.asCoroutineDispatcher()
    private var engine: LlmEngine? = null

    /** Bumped on every successful load, so callers can tell their chats belong to an old engine. */
    @Volatile var generation = 0
        private set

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
                val e = LiteRtLmEngine(EngineSpec(modelFile = file, cacheDir = File(context.cacheDir, "litertlm")))
                val sec = e.load()
                if (_state.value != EngineState.Loading(name)) {
                    // Unloaded while loading.
                    e.close()
                    return@launch
                }
                engine = e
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
        }
    }

    /** The model file to load for the current setting, or null when none is on the phone. */
    fun resolveModel(): File? {
        val e2b = File(modelsDir, E2B_FILE).takeIf { it.exists() }
        val e4b = File(modelsDir, E4B_FILE).takeIf { it.exists() }
        return when (settings.model.value) {
            ModelChoice.E2B -> e2b
            ModelChoice.E4B -> e4b
            ModelChoice.AUTO -> if (e4b != null && totalRamGb() >= 12) e4b else e2b ?: e4b
        }
    }

    private fun totalRamGb(): Double {
        val mem = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(mem)
        return mem.totalMem / 1e9
    }

    companion object {
        const val E2B_FILE = "gemma-4-E2B-it.litertlm"
        const val E4B_FILE = "gemma-4-E4B-it.litertlm"
        private const val TAG = "Argus"

        fun label(file: File) = when (file.name) {
            E4B_FILE -> "Gemma 4 E4B"
            E2B_FILE -> "Gemma 4 E2B"
            else -> file.nameWithoutExtension
        }
    }
}
