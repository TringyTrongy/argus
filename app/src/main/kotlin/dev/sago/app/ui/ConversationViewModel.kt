package dev.sago.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.sago.app.chat.Activity
import dev.sago.app.chat.ScreenContext
import dev.sago.app.data.Conversation
import dev.sago.app.data.ConversationSummary
import dev.sago.app.engine.EngineState
import dev.sago.app.graph
import dev.sago.app.settings.HistoryMode
import dev.sago.app.settings.ModelChoice
import dev.sago.app.settings.SearchProvider
import dev.sago.app.voice.SpeechState
import dev.sago.app.voice.VoiceEvent
import dev.sago.app.voice.VoiceState
import android.provider.OpenableColumns
import android.util.Log
import dev.sago.app.engine.SagoService
import dev.sago.app.engine.EngineHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class UiState(
    val engine: EngineState = EngineState.Unloaded,
    val activity: Activity = Activity.IDLE,
    val online: Boolean = false,
    val conversation: Conversation = Conversation(),
    val summaries: List<ConversationSummary> = emptyList(),
    val historyMode: HistoryMode = HistoryMode.SINGLE_THREAD,
    val model: ModelChoice = ModelChoice.AUTO,
    val modelsDir: String = "",
    val voice: VoiceState = VoiceState.IDLE,
    val partial: String = "",
    val speech: SpeechState = SpeechState.Unloaded,
    /** The RealSense is streaming for Sago (a question, or its feed screen a moment ago): the camera lamp and picture show. */
    val camera: Boolean = false,
) {
    val field: FieldState
        get() = when {
            online -> FieldState.ONLINE
            voice == VoiceState.LISTENING -> FieldState.LISTENING
            voice == VoiceState.SPEAKING -> FieldState.SPEAKING
            activity == Activity.THINKING || voice == VoiceState.THINKING -> FieldState.THINKING
            engine is EngineState.Loading -> FieldState.LOADING
            engine is EngineState.MissingModel || engine is EngineState.Failed || engine is EngineState.Paused -> FieldState.MISSING
            else -> FieldState.IDLE
        }
}

class ConversationViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app.graph

    private data class Live(val activity: Activity, val online: Boolean, val voice: VoiceState, val partial: String, val camera: Boolean)

    val state: StateFlow<UiState> = combine(
        combine(g.assistant.activity, g.network.activeCalls, g.voice.state, g.voice.partial, g.realSense.state) { a, n, v, p, c ->
            Live(a, n > 0, v, p, (c as? dev.sago.realsense.RealSense.State.Ready)?.streaming == true)
        },
        combine(g.engine.state, g.speech.state) { e, s -> e to s },
        g.store.current,
        g.store.summaries,
        combine(g.settings.historyMode, g.settings.model) { h, m -> h to m },
    ) { live, (engine, speech), conversation, summaries, (mode, model) ->
        UiState(
            engine, live.activity, live.online, conversation, summaries, mode, model, g.engine.modelsDir.absolutePath,
            live.voice, live.partial, speech, live.camera,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UiState(modelsDir = g.engine.modelsDir.absolutePath))

    /** Set in the assist overlay so typed questions carry the screen as well. */
    var screenContext: (() -> ScreenContext?)? = null

    fun send(text: String, image: Uri?) = g.assistant.send(text, image, screen = screenContext?.invoke())
    fun stop() {
        if (g.voice.state.value != VoiceState.IDLE) g.voice.tap() else g.assistant.stop()
    }

    /** The talk key. The caller has already been granted RECORD_AUDIO. */
    fun talk() = g.voice.tap()
    val voiceEvents: SharedFlow<VoiceEvent> = g.voice.events
    val voiceLevel: () -> Float = g.voice::level
    fun checkSpeech() = g.speech.ensureLoaded()
    fun checkModel() = g.engine.ensureLoaded()

    /** Returns the cleared conversation so the screen can offer undo, or null if there was nothing to clear. */
    fun newConversation(): Conversation? {
        g.assistant.stop()
        g.assistant.reset()
        return g.store.startNew(g.settings.historyMode.value)
    }

    fun undoClear(c: Conversation) {
        g.assistant.reset()
        g.store.restore(c)
    }

    /** Called when the undo window closes without undo. */
    fun forget(c: Conversation) {
        if (g.settings.historyMode.value == HistoryMode.SINGLE_THREAD) g.store.discard(c)
    }

    fun open(id: String) {
        if (id == g.store.current.value.id) return
        g.assistant.stop()
        g.assistant.reset()
        g.store.select(id)
    }

    fun delete(id: String): Conversation? {
        if (id == g.store.current.value.id) {
            g.assistant.stop()
            g.assistant.reset()
        }
        return g.store.delete(id)
    }

    fun discard(c: Conversation) = g.store.discard(c)
    fun setHistoryMode(mode: HistoryMode) = g.settings.setHistoryMode(mode)
    fun setModel(choice: ModelChoice) = g.settings.setModel(choice)

    // ---- Setup ----

    private val _importProgress = MutableStateFlow<Float?>(null)
    /** Copying a model file the user picked: 0..1, or null when idle. */
    val importProgress: StateFlow<Float?> = _importProgress.asStateFlow()

    /** Copies a picked .litertlm file into the models folder, then loads it. */
    fun importModel(uri: Uri) {
        if (_importProgress.value != null) return
        _importProgress.value = 0f
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val app = getApplication<Application>()
                val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) to c.getLong(1) else null
                }
                val target = if (name?.first?.contains("E4B", ignoreCase = true) == true) EngineHost.E4B_FILE else EngineHost.E2B_FILE
                val size = name?.second ?: -1L
                val dir = g.engine.modelsDir.apply { mkdirs() }
                val tmp = File(dir, "$target.part")
                app.contentResolver.openInputStream(uri)!!.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 20)
                        var copied = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            copied += n
                            if (size > 0) _importProgress.value = copied.toFloat() / size
                        }
                    }
                }
                check(tmp.renameTo(File(dir, target))) { "Could not save the model" }
                g.engine.ensureLoaded()
            } catch (t: Throwable) {
                Log.e("Sago", "Model import failed", t)
            } finally {
                _importProgress.value = null
            }
        }
    }

    private val _speechDownload = MutableStateFlow<Float?>(null)
    val speechDownload: StateFlow<Float?> = _speechDownload.asStateFlow()

    fun downloadSpeech() {
        if (_speechDownload.value != null) return
        _speechDownload.value = 0f
        viewModelScope.launch {
            try {
                g.speech.downloadAsr(g.network) { _speechDownload.value = it }
            } catch (t: Throwable) {
                Log.e("Sago", "Speech model download failed", t)
            } finally {
                _speechDownload.value = null
            }
        }
    }

    val wakeWordEnabled: StateFlow<Boolean> = g.settings.wakeWord
    val wakeState = g.wake.state

    fun setWakeWord(on: Boolean) {
        g.settings.setWakeWord(on)
        SagoService.start(getApplication(), wake = on)
    }

    fun finishSetup() {
        g.settings.setupDone = true
    }

    val setupDone: Boolean get() = g.settings.setupDone
    val voices = g.speech.voices
    val voiceId = g.speech.voiceId
    val voiceSwitching = g.speech.switching
    val voiceFirstAudioMs = g.speech.firstAudioMs
    /** Picks a voice and plays a sample with it, unless Sago is in the middle of a voice turn. */
    fun selectVoice(id: String) {
        if (g.voice.state.value == VoiceState.IDLE) g.speech.select(id)
    }
    val searchProvider = g.settings.searchProvider
    fun setSearchProvider(p: SearchProvider) = g.settings.setSearchProvider(p)
    var exaKey: String
        get() = g.settings.exaKey
        set(value) { g.settings.exaKey = value }
    var braveKey: String
        get() = g.settings.braveKey
        set(value) { g.settings.braveKey = value }
    var homeCity: String
        get() = g.settings.homeCity
        set(value) { g.settings.homeCity = value }
}
