package dev.argus.app

import android.app.Application
import android.content.Context
import dev.argus.app.chat.Assistant
import dev.argus.app.data.ConversationStore
import dev.argus.app.engine.EngineHost
import dev.argus.app.net.NetworkTracker
import dev.argus.app.net.SearchService
import dev.argus.app.settings.Settings
import dev.argus.app.voice.SpeechHost
import dev.argus.app.voice.VoiceLoop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

class ArgusApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
    }
}

/** Process-wide singletons. The engine lives here so the service and the UI share one warm model. */
class AppGraph(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = Settings(context)
    val network = NetworkTracker()
    val store = ConversationStore(File(context.filesDir, "conversations"), settings)
    val engine = EngineHost(context, settings, scope)
    val search = SearchService(context, settings, network)
    val assistant = Assistant(context, engine, store, search, scope)
    val speech = SpeechHost(context, scope)
    val voice = VoiceLoop(context, speech, engine, assistant)
}

val Context.graph: AppGraph get() = (applicationContext as ArgusApp).graph
