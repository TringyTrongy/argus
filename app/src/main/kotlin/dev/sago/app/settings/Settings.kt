package dev.sago.app.settings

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

/** Which web search provider web_search uses first; the other is the fallback when it has a key. */
enum class SearchProvider(val label: String) { FREE("DuckDuckGo"), EXA("Exa"), BRAVE("Brave Search"), OFF("Off") }

/** User preferences, persisted in SharedPreferences and exposed as flows. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("sago", Context.MODE_PRIVATE)

    private val _historyMode = MutableStateFlow(enumPref(KEY_HISTORY, HistoryMode.SINGLE_THREAD))
    val historyMode: StateFlow<HistoryMode> = _historyMode.asStateFlow()

    private val _model = MutableStateFlow(enumPref(KEY_MODEL, ModelChoice.AUTO))
    val model: StateFlow<ModelChoice> = _model.asStateFlow()

    private val _searchProvider = MutableStateFlow(enumPref(KEY_SEARCH, SearchProvider.FREE))
    val searchProvider: StateFlow<SearchProvider> = _searchProvider.asStateFlow()

    fun setSearchProvider(p: SearchProvider) {
        prefs.edit().putString(KEY_SEARCH, p.name).apply()
        _searchProvider.value = p
    }

    /** API keys stay in app-private storage on the phone; they are sent only to their own provider. */
    var exaKey: String
        get() = prefs.getString(KEY_EXA, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_EXA, value.trim()).apply()
    var braveKey: String
        get() = prefs.getString(KEY_BRAVE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_BRAVE, value.trim()).apply()

    /** Where "what's the weather?" is about when no place is named. */
    var homeCity: String
        get() = prefs.getString(KEY_HOME_CITY, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_HOME_CITY, value.trim()).apply()

    private val _wakeWord = MutableStateFlow(prefs.getBoolean(KEY_WAKE, false))
    /** "Hey Sago" listens all the time while on. Off by default: it costs battery and can false-trigger. */
    val wakeWord: StateFlow<Boolean> = _wakeWord.asStateFlow()

    fun setWakeWord(on: Boolean) {
        prefs.edit().putBoolean(KEY_WAKE, on).apply()
        _wakeWord.value = on
    }

    private val _onlyMyVoice = MutableStateFlow(prefs.getBoolean(KEY_ONLY_MY_VOICE, false))
    /** Answer only the trained voice: other voices don't wake Sago, join a question or cut in. */
    val onlyMyVoice: StateFlow<Boolean> = _onlyMyVoice.asStateFlow()

    fun setOnlyMyVoice(on: Boolean) {
        android.util.Log.i("Sago", "Only my voice: ${if (on) "on" else "off"}")
        prefs.edit().putBoolean(KEY_ONLY_MY_VOICE, on).apply()
        _onlyMyVoice.value = on
    }

    private val _voice = MutableStateFlow(prefs.getString(KEY_VOICE, "").orEmpty())
    /** The chosen voice's id (see SpeechHost.VoiceOption); empty means the automatic choice. */
    val voice: StateFlow<String> = _voice.asStateFlow()

    fun setVoice(id: String) {
        prefs.edit().putString(KEY_VOICE, id).apply()
        _voice.value = id
    }

    /** First-run setup has been completed or skipped. */
    var setupDone: Boolean
        get() = prefs.getBoolean(KEY_SETUP, false)
        set(value) = prefs.edit().putBoolean(KEY_SETUP, value).apply()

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
        const val KEY_SEARCH = "search_provider"
        const val KEY_WAKE = "wake_word"
        const val KEY_SETUP = "setup_done"
        const val KEY_EXA = "exa_key"
        const val KEY_BRAVE = "brave_key"
        const val KEY_HOME_CITY = "home_city"
        const val KEY_VOICE = "voice"
        const val KEY_ONLY_MY_VOICE = "only_my_voice"
    }
}
