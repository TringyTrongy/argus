package dev.argus.app.data

import android.util.Log
import com.google.gson.Gson
import dev.argus.app.settings.HistoryMode
import dev.argus.app.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Conversations as one JSON file each under [dir]. The open conversation is held in memory and
 * written whenever a turn is added or finished; streaming deltas stay in memory only.
 */
class ConversationStore(private val dir: File, private val settings: Settings) {

    private val gson = Gson()
    private val lock = Any()

    private val _current: MutableStateFlow<Conversation>
    val current: StateFlow<Conversation>

    private val _summaries = MutableStateFlow<List<ConversationSummary>>(emptyList())
    /** Saved conversations, newest first. */
    val summaries: StateFlow<List<ConversationSummary>> = _summaries.asStateFlow()

    init {
        dir.mkdirs()
        val open = settings.currentConversationId?.let(::read) ?: Conversation()
        _current = MutableStateFlow(open)
        current = _current.asStateFlow()
        settings.currentConversationId = open.id
        _summaries.value = dir.listFiles { f -> f.extension == "json" }.orEmpty()
            .mapNotNull { f -> read(f.nameWithoutExtension)?.summary() }
            .sortedByDescending { it.updatedAt }
    }

    fun addTurn(turn: Turn) = mutate(persist = true) { it.copy(turns = it.turns + turn) }

    /** Changes one turn of the open conversation. Pass [persist] when the turn is finished. */
    fun removeTurns(ids: Set<String>) = mutate(persist = true) { c -> c.copy(turns = c.turns.filterNot { it.id in ids }) }

    fun updateTurn(id: String, persist: Boolean = false, change: (Turn) -> Turn) =
        mutate(persist) { c -> c.copy(turns = c.turns.map { if (it.id == id) change(it) else it }) }

    /**
     * Opens a fresh conversation and returns the previous one (null if it was empty). In
     * [HistoryMode.SINGLE_THREAD] the previous one is removed from disk; pass it to [restore] to
     * undo, or to [discard] once the undo window has passed.
     */
    fun startNew(mode: HistoryMode): Conversation? = synchronized(lock) {
        val old = _current.value
        if (old.turns.isEmpty()) return null
        if (mode == HistoryMode.SINGLE_THREAD) {
            file(old.id).delete()
            _summaries.value = _summaries.value.filterNot { it.id == old.id }
        }
        open(Conversation())
        old
    }

    /** Puts back a conversation removed by [startNew] or [delete] and opens it. */
    fun restore(conversation: Conversation) = synchronized(lock) {
        write(conversation)
        open(conversation)
    }

    /** Deletes the images of a conversation that is gone for good. */
    fun discard(conversation: Conversation) {
        conversation.turns.mapNotNull { it.imagePath }.forEach { File(it).delete() }
    }

    fun select(id: String) {
        synchronized(lock) {
            if (id == _current.value.id) return
            read(id)?.let(::open)
        }
    }

    /** Removes a saved conversation; returns it so the caller can offer undo. */
    fun delete(id: String): Conversation? = synchronized(lock) {
        val gone = if (id == _current.value.id) _current.value else read(id)
        file(id).delete()
        _summaries.value = _summaries.value.filterNot { it.id == id }
        if (id == _current.value.id) open(Conversation())
        gone
    }

    private fun open(conversation: Conversation) {
        _current.value = conversation
        settings.currentConversationId = conversation.id
    }

    private fun mutate(persist: Boolean, change: (Conversation) -> Conversation) = synchronized(lock) {
        val next = change(_current.value).copy(updatedAt = System.currentTimeMillis())
        _current.value = next
        if (persist) write(next)
    }

    private fun write(c: Conversation) {
        if (c.turns.isEmpty()) return
        val tmp = File(dir, "${c.id}.json.tmp")
        tmp.writeText(gson.toJson(c))
        tmp.renameTo(file(c.id))
        _summaries.value = (_summaries.value.filterNot { it.id == c.id } + c.summary()).sortedByDescending { it.updatedAt }
    }

    private fun read(id: String): Conversation? = runCatching {
        file(id).takeIf { it.exists() }?.readText()?.let { gson.fromJson(it, Conversation::class.java) }
    }.onFailure { Log.w("Argus", "Unreadable conversation $id", it) }.getOrNull()

    private fun file(id: String) = File(dir, "$id.json")

    private fun Conversation.summary() = ConversationSummary(id, title, updatedAt, turns.size)
}
