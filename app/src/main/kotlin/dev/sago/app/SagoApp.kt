package dev.sago.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.PowerManager
import dev.sago.app.assist.SagoSession
import dev.sago.app.assist.SagoInteractionService
import dev.sago.app.chat.Activity
import dev.sago.app.chat.Assistant
import dev.sago.app.engine.EngineState
import dev.sago.app.engine.PowerPolicy
import dev.sago.app.voice.ControlMode
import dev.sago.app.voice.Earcon
import dev.sago.app.voice.VoiceState
import dev.sago.app.voice.WakeWord
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.sago.app.data.ConversationStore
import dev.sago.app.engine.EngineHost
import dev.sago.app.net.NetworkTracker
import dev.sago.app.net.SearchService
import dev.sago.app.settings.Settings
import dev.sago.app.voice.SpeechHost
import dev.sago.app.voice.VoiceLoop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

class SagoApp : Application() {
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
    val voiceId = dev.sago.app.voice.VoiceId(context, speech, settings)
    val voice = VoiceLoop(context, speech, engine, assistant, voiceId)
    val power = PowerPolicy(context)
    val wake = WakeWord(context, speech, voice, power, voiceId, scope) { handoff ->
        if (!voice.ready) return@WakeWord false
        Earcon.wake(context)
        if (!voice.startFromWake(handoff)) return@WakeWord false
        // Light the screen so the user sees Sago heard them; with it dark, Android also closed the
        // overlay at once. The overlay keeps it on while it shows; this lock only wakes it.
        @Suppress("DEPRECATION")
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "sago:wake")
            .acquire(3_000)
        // When Sago is the default assistant, show the overlay too, with a capture of the screen. It is
        // used only if the question turns out to be about the screen ("what's this?").
        SagoInteractionService.instance?.showSession(
            Bundle().apply { putBoolean(SagoSession.EXTRA_WAKE, true) },
            android.service.voice.VoiceInteractionSession.SHOW_WITH_ASSIST or android.service.voice.VoiceInteractionSession.SHOW_WITH_SCREENSHOT,
        )
        true
    }

    val training = dev.sago.app.voice.VoiceTraining(speech, wake, voiceId, scope)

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
                    // Nothing on screen to work on: command mode ends with it, and the mic closes.
                    if (ControlMode.active.value) {
                        ControlMode.exit("the screen went off")
                        voice.cancel()
                    }
                    if (assistant.activity.value == Activity.IDLE && voice.state.value == VoiceState.IDLE) engine.maybeSwap()
                }
            },
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            Context.RECEIVER_NOT_EXPORTED,
        )
        // Command mode keeps a voice session open between things to do, and closes it when it ends.
        scope.launch {
            ControlMode.active.collect { on ->
                withContext(Dispatchers.Main) { if (on) voice.startControl() else voice.stopControl() }
            }
        }
        // Development builds only: `adb shell am broadcast -a dev.sago.app.ASR_BENCH` runs every
        // speech recognizer on the last few things said and logs speed and text side by side.
        if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) = voice.benchmarkAsr()
                },
                IntentFilter("dev.sago.app.ASR_BENCH"),
                Context.RECEIVER_EXPORTED,
            )
            // `adb shell am broadcast -a dev.sago.app.LLM_PROBE --es prompt "..." [--es mtp on|off]`
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        val prompt = i.getStringExtra("prompt") ?: return
                        val mtp = i.getStringExtra("mtp")?.let { it == "on" }
                        scope.launch {
                            if (mtp != null && mtp != engine.speculative) {
                                engine.reloadWith(mtp)
                                engine.state.first { it is EngineState.Ready || it is EngineState.Failed }
                            }
                            assistant.probe(prompt, withHistory = i.getStringExtra("history") == "on", withTools = i.getStringExtra("tools") == "on", sampled = i.getStringExtra("sampled") == "on", turns = i.getStringExtra("turns")?.toIntOrNull() ?: 1, historyMax = i.getStringExtra("historyMax")?.toIntOrNull() ?: Int.MAX_VALUE)
                        }
                    }
                },
                IntentFilter("dev.sago.app.LLM_PROBE"),
                Context.RECEIVER_EXPORTED,
            )
            // `adb shell am broadcast -a dev.sago.app.ASK --es text "..."`: a question typed from the computer,
            // answered as a spoken one is (same routing, search and actions), with what the voice would say logged.
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        val text = i.getStringExtra("text") ?: return
                        // `--es photo looktest/x.jpg`: that file (in the app's own files) stands in for the camera.
                        i.getStringExtra("photo")?.let { assistant.debugPhoto = File(c.filesDir, it) }
                        val t0 = System.nanoTime()
                        var first: Double? = null
                        android.util.Log.i("Sago", "Ask: $text")
                        val chunker = dev.sago.app.voice.SpeechChunker {
                            if (first == null) first = (System.nanoTime() - t0) / 1e6
                            android.util.Log.i("Sago", "Ask would say: ${it.text}")
                        }
                        assistant.send(
                            text,
                            hooks = Assistant.Hooks(
                                onDelta = chunker::add,
                                onFiller = { android.util.Log.i("Sago", "Ask would say (filler): $it") },
                                onComplete = { ok ->
                                    if (ok) chunker.finish()
                                    android.util.Log.i("Sago", "Ask done (ok $ok): first speech %s ms, all %.0f ms"
                                        .format(first?.let { "%.0f".format(it) } ?: "-", (System.nanoTime() - t0) / 1e6))
                                },
                            ),
                        )
                    }
                },
                IntentFilter("dev.sago.app.ASK"),
                Context.RECEIVER_EXPORTED,
            )
            // `adb shell am broadcast -a dev.sago.app.SHOW [--ez wake true]`: opens the overlay with a capture of
            // the screen, as the power-button long press (or "Hey Sago") does.
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        val shown = SagoInteractionService.instance?.showSession(
                            Bundle().apply { putBoolean(SagoSession.EXTRA_WAKE, i.getBooleanExtra("wake", false)) },
                            android.service.voice.VoiceInteractionSession.SHOW_WITH_ASSIST or android.service.voice.VoiceInteractionSession.SHOW_WITH_SCREENSHOT,
                        )
                        android.util.Log.i("Sago", "Show overlay: ${if (shown == null) "Sago isn't the assistant" else "asked"}")
                    }
                },
                IntentFilter("dev.sago.app.SHOW"),
                Context.RECEIVER_EXPORTED,
            )
            // `adb shell am broadcast -a dev.sago.app.PICK --es said "tap the first video" --es file <outline in files/>`:
            // which element the model picks on a screen listed the way screen control lists it.
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        val said = i.getStringExtra("said") ?: return
                        val file = File(context.getExternalFilesDir(null), i.getStringExtra("file") ?: return)
                        assistant.debugPick(said, file.readText())
                    }
                },
                IntentFilter("dev.sago.app.PICK"),
                Context.RECEIVER_EXPORTED,
            )
            // `adb shell am broadcast -a dev.sago.app.VOICE_ID_BENCH`: voiceprint separation on the phone's TTS voices.
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        val s = speech.speaker ?: return android.util.Log.w("Sago", "Voice ID bench: no speaker model").let { }
                        val files = File(context.getExternalFilesDir(null), "voiceid-bench")
                        scope.launch(Dispatchers.IO) {
                            when {
                                i.getStringExtra("mode") == "mixed" -> dev.sago.app.voice.VoiceIdBench.runMixed(files, speech)
                                files.isDirectory -> dev.sago.app.voice.VoiceIdBench.runFiles(files, s)
                                else -> dev.sago.app.voice.VoiceIdBench.run(context, s)
                            }
                        }
                    }
                },
                IntentFilter("dev.sago.app.VOICE_ID_BENCH"),
                Context.RECEIVER_EXPORTED,
            )
            // `adb shell am broadcast -a dev.sago.app.VOICE_ID_ENROLL --es file bria.wav`: trains "only my voice" on a
            // recording in files/voiceid-bench (five 3.5 s pieces), to check the screens; "Forget my voice" undoes it.
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        val f = File(File(context.getExternalFilesDir(null), "voiceid-bench"), i.getStringExtra("file") ?: return)
                        scope.launch(Dispatchers.IO) {
                            val s = dev.sago.core.audio.Wav.read(f).resampled(16000).samples
                            voiceId.enroll((0 until 5).map { k -> s.copyOfRange(k * 56000, (k + 1) * 56000) })
                            training.open()
                        }
                    }
                },
                IntentFilter("dev.sago.app.VOICE_ID_ENROLL"),
                Context.RECEIVER_EXPORTED,
            )
            // `adb shell am broadcast -a dev.sago.app.READ_PAGE --es url https://...`: what the page reader gets.
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        val url = i.getStringExtra("url") ?: return
                        scope.launch {
                            val page = search.read(url)
                            android.util.Log.i("Sago", "Read test: \"${page?.title}\" ${page?.text?.take(400)?.replace('\n', ' ')}")
                        }
                    }
                },
                IntentFilter("dev.sago.app.READ_PAGE"),
                Context.RECEIVER_EXPORTED,
            )
        }
    }
}

val Context.graph: AppGraph get() = (applicationContext as SagoApp).graph
