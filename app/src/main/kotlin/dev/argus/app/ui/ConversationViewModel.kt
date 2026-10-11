package dev.argus.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.argus.app.chat.Activity
import dev.argus.app.chat.ScreenContext
import dev.argus.app.data.Conversation
import dev.argus.app.data.ConversationSummary
import dev.argus.app.engine.EngineState
import dev.argus.app.graph
import dev.argus.app.settings.HistoryMode
import dev.argus.app.settings.ModelChoice
import dev.argus.app.settings.SearchProvider
import dev.argus.app.voice.SpeechState
import dev.argus.app.voice.VoiceEvent
import dev.argus.app.voice.VoiceState
import kotlinx.coroutines.flow.SharedFlow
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
) {
    val field: FieldState
        get() = when {
            online -> FieldState.ONLINE
            voice == VoiceState.LISTENING -> FieldState.LISTENING
            voice == VoiceState.SPEAKING -> FieldState.SPEAKING
            activity == Activity.THINKING || voice == VoiceState.THINKING -> FieldState.THINKING
            engine is EngineState.Loading -> FieldState.LOADING
            engine is EngineState.MissingModel || engine is EngineState.Failed -> FieldState.MISSING
            else -> FieldState.IDLE
        }
}

class ConversationViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app.graph

    private data class Live(val activity: Activity, val online: Boolean, val voice: VoiceState, val partial: String)

    val state: StateFlow<UiState> = combine(
        combine(g.assistant.activity, g.network.activeCalls, g.voice.state, g.voice.partial) { a, n, v, p -> Live(a, n > 0, v, p) },
        combine(g.engine.state, g.speech.state) { e, s -> e to s },
        g.store.current,
        g.store.summaries,
        combine(g.settings.historyMode, g.settings.model) { h, m -> h to m },
    ) { live, (engine, speech), conversation, summaries, (mode, model) ->
        UiState(
            engine, live.activity, live.online, conversation, summaries, mode, model, g.engine.modelsDir.absolutePath,
            live.voice, live.partial, speech,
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
    val searchProvider = g.settings.searchProvider
    fun setSearchProvider(p: SearchProvider) = g.settings.setSearchProvider(p)
    var exaKey: String
        get() = g.settings.exaKey
        set(value) { g.settings.exaKey = value }
    var braveKey: String
        get() = g.settings.braveKey
        set(value) { g.settings.braveKey = value }
}
