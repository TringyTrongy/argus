package dev.argus.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.argus.app.chat.Activity
import dev.argus.app.data.Conversation
import dev.argus.app.data.ConversationSummary
import dev.argus.app.engine.EngineState
import dev.argus.app.graph
import dev.argus.app.settings.HistoryMode
import dev.argus.app.settings.ModelChoice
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
) {
    val field: FieldState
        get() = when {
            online -> FieldState.ONLINE
            activity == Activity.THINKING -> FieldState.THINKING
            engine is EngineState.Loading -> FieldState.LOADING
            engine is EngineState.MissingModel || engine is EngineState.Failed -> FieldState.MISSING
            else -> FieldState.IDLE
        }
}

class ConversationViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app.graph

    val state: StateFlow<UiState> = combine(
        combine(g.engine.state, g.assistant.activity, g.network.activeCalls) { e, a, n -> Triple(e, a, n > 0) },
        g.store.current,
        g.store.summaries,
        g.settings.historyMode,
        g.settings.model,
    ) { (engine, activity, online), conversation, summaries, mode, model ->
        UiState(engine, activity, online, conversation, summaries, mode, model, g.engine.modelsDir.absolutePath)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UiState(modelsDir = g.engine.modelsDir.absolutePath))

    fun send(text: String, image: Uri?) = g.assistant.send(text, image)
    fun stop() = g.assistant.stop()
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
}
