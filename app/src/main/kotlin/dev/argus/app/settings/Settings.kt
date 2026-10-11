package dev.argus.app.settings

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** How conversations are kept. */
enum class HistoryMode {
    /** One running conversation; "New conversation" clears it. */
    SINGLE_THREAD,
    /** Every conversation is saved and can be reopened. */
    HISTORY,
}

/** Which Gemma 4 file to load. AUTO prefers E4B when it is present and the phone has the memory for it. */
enum class ModelChoice(val label: String) { AUTO("Automatic"), E2B("Gemma 4 E2B"), E4B("Gemma 4 E4B") }

/** User preferences, persisted in SharedPreferences and exposed as flows. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("argus", Context.MODE_PRIVATE)

    private val _historyMode = MutableStateFlow(enumPref(KEY_HISTORY, HistoryMode.SINGLE_THREAD))
    val historyMode: StateFlow<HistoryMode> = _historyMode.asStateFlow()

    private val _model = MutableStateFlow(enumPref(KEY_MODEL, ModelChoice.AUTO))
    val model: StateFlow<ModelChoice> = _model.asStateFlow()

    var currentConversationId: String?
        get() = prefs.getString(KEY_CURRENT, null)
        set(value) = prefs.edit().putString(KEY_CURRENT, value).apply()

    fun setHistoryMode(mode: HistoryMode) {
        prefs.edit().putString(KEY_HISTORY, mode.name).apply()
        _historyMode.value = mode
    }

    fun setModel(choice: ModelChoice) {
        prefs.edit().putString(KEY_MODEL, choice.name).apply()
        _model.value = choice
    }

    private inline fun <reified T : Enum<T>> enumPref(key: String, default: T): T =
        prefs.getString(key, null)?.let { name -> enumValues<T>().firstOrNull { it.name == name } } ?: default

    private companion object {
        const val KEY_HISTORY = "history_mode"
        const val KEY_MODEL = "model"
        const val KEY_CURRENT = "current_conversation"
    }
}
