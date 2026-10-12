package dev.argus.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.PowerManager
import dev.argus.app.assist.ArgusSession
import dev.argus.app.assist.ArgusInteractionService
import dev.argus.app.chat.Activity
import dev.argus.app.chat.Assistant
import dev.argus.app.engine.EngineState
import dev.argus.app.engine.PowerPolicy
import dev.argus.app.voice.Earcon
import dev.argus.app.voice.VoiceState
import dev.argus.app.voice.WakeWord
import kotlinx.coroutines.launch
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

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Android is short of memory: prefer E2B from the next turn on.
        if (level >= TRIM_MEMORY_RUNNING_LOW && level != TRIM_MEMORY_UI_HIDDEN) graph.engine.preferLight = true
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
    val speech = SpeechHost(context, settings, scope)
    val voice = VoiceLoop(context, speech, engine, assistant)
    val power = PowerPolicy(context)
    val wake = WakeWord(context, speech, voice, power, scope) { level ->
        if (!voice.ready) return@WakeWord
        Earcon.wake()
        voice.startFromWake(level)
        // Light the screen so the user sees Argus heard them; with it dark, Android also closed the
        // overlay at once. The overlay keeps it on while it shows; this lock only wakes it.
        @Suppress("DEPRECATION")
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "argus:wake")
            .acquire(3_000)
        // When Argus is the default assistant, show the overlay too (without the screenshot).
        ArgusInteractionService.instance?.showSession(Bundle().apply { putBoolean(ArgusSession.EXTRA_WAKE, true) }, 0)
    }

    init {
        // Heat: E2B while the phone is warm, nothing at all when it is critically hot; back up as it cools.
        scope.launch {
            power.state.collect { p ->
                engine.preferLight = p.warm
                val idle = assistant.activity.value == Activity.IDLE && voice.state.value == VoiceState.IDLE
                when {
                    p.critical && idle && engine.state.value is EngineState.Ready -> engine.pause("the phone is hot")
                    !p.hot && engine.state.value is EngineState.Paused -> engine.ensureLoaded()
                    idle -> engine.maybeSwap()
                }
            }
        }
        // A loaded model gets its conversation prefilled before the user asks anything.
        scope.launch {
            engine.state.collect { if (it is EngineState.Ready) assistant.prepare() }
        }
        // A finished turn is the moment to change models if the preference moved during it.
        scope.launch {
            assistant.activity.collect { if (it == Activity.IDLE && voice.state.value == VoiceState.IDLE) engine.maybeSwap() }
        }
        // So is the screen going off: nobody is waiting on the model. Right after a restart the old
        // process's memory isn't back yet and AUTO picks E2B; this moves up to E4B once it is.
        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    if (assistant.activity.value == Activity.IDLE && voice.state.value == VoiceState.IDLE) engine.maybeSwap()
                }
            },
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            Context.RECEIVER_NOT_EXPORTED,
        )
    }
}

val Context.graph: AppGraph get() = (applicationContext as ArgusApp).graph
