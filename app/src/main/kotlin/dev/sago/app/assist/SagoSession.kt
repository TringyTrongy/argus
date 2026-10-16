package dev.sago.app.assist

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.PowerManager
import android.service.voice.VoiceInteractionSession
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.sago.app.MainActivity
import dev.sago.app.chat.ScreenContext
import dev.sago.app.graph
import dev.sago.app.ui.ConversationViewModel
import dev.sago.app.ui.theme.SagoTheme
import dev.sago.app.voice.VoiceState
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch

/**
 * One power-button long press: an overlay over whatever is on screen. It starts listening at once,
 * and the first question asked here carries the screenshot and the on-screen text. Follow-ups build
 * on that answer: on the phone, resending the screen added ~300 tokens and ~0.5 s to every turn, and
 * the model answered even "Hello" with a description of the screen.
 */
class SagoSession(context: Context) : VoiceInteractionSession(context), LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry
    override val viewModelStore = ViewModelStore()

    private val g = context.graph
    private val vm: ConversationViewModel by lazy {
        ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory.getInstance(context.applicationContext as Application))[ConversationViewModel::class.java]
    }

    @Volatile private var screenshot: Bitmap? = null
    private var fromWake = false
    /** Sago is hiding the overlay to act on the app below; its spoken reply goes on. */
    @Volatile private var leaving = false
    private var leaveJob: kotlinx.coroutines.Job? = null
    @Volatile private var screenText: String? = null
    /** The app the overlay opened over: where "search for cats" searches. */
    @Volatile private var screenApp: String? = null
    private val screenAttached = mutableStateOf(false)
    /** Conversation length when the overlay opened; the overlay shows only what happens after. */
    private val startTurns = mutableStateOf(0)

    override fun onCreate() {
        super.onCreate()
        savedState.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        window.window?.let { w ->
            WindowCompat.setDecorFitsSystemWindows(w, false)
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    override fun onCreateContentView(): View = ComposeView(context).apply {
        setViewTreeLifecycleOwner(this@SagoSession)
        setViewTreeSavedStateRegistryOwner(this@SagoSession)
        setViewTreeViewModelStoreOwner(this@SagoSession)
        setContent {
            SagoTheme {
                AssistOverlay(
                    vm = vm,
                    screenAttached = screenAttached.value,
                    fromTurn = startTurns.value,
                    onDismiss = ::hide,
                    onOpenApp = ::openApp,
                    onOpenCamera = ::openCamera,
                    micGranted = { context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
                )
            }
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        fromWake = args?.getBoolean(EXTRA_WAKE) == true
        // "Hey Sago" can come with the screen dark and locked: turn it on and show over the lock screen.
        window.window?.let { w ->
            @Suppress("DEPRECATION")
            val flags = WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            if (fromWake) w.addFlags(flags) else w.clearFlags(flags)
        }
        screenshot = null
        screenText = null
        screenApp = null
        screenAttached.value = false
        startTurns.value = g.store.current.value.turns.size
        val sent = AtomicBoolean(false)
        val provider = provider@{
            // "Hey Sago" comes over whatever is on screen, rarely about it: the capture is kept for a
            // question that turns out to be ("what's this?"), not sent with every first question.
            if (sent.get() || fromWake) return@provider null
            ScreenContext(screenshot, screenText, pkg = screenApp).takeIf { it.screenshot != null || it.text != null }?.also { sent.set(true) }
        }
        g.voice.screenContext = provider
        vm.screenContext = provider
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        leaving = false
        leaveJob?.cancel()
        leaveJob = g.scope.launch(kotlinx.coroutines.Dispatchers.Main) {
            g.assistant.actions.leave.collect {
                leaving = true
                hide()
            }
        }
        g.engine.ensureLoaded()
        g.speech.ensureLoaded()
        // Voice first: listen straight away when everything is ready.
        val micOk = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micOk && g.voice.ready && g.voice.state.value == VoiceState.IDLE) g.voice.tap()
    }

    override fun onHandleAssist(state: AssistState) {
        screenText = ScreenText.from(state.assistStructure) ?: screenText
        screenApp = state.assistStructure?.activityComponent?.packageName ?: screenApp
        captured()
    }

    override fun onHandleScreenshot(bitmap: Bitmap?) {
        if (bitmap != null) screenshot = bitmap
        captured()
    }

    private fun captured() {
        val has = screenshot != null || screenText != null || screenApp != null
        // The chip says the screen goes with the question; after "Hey Sago" it goes only if asked about.
        screenAttached.value = (screenshot != null || screenText != null) && !fromWake
        g.assistant.assistScreen = if (has) ScreenContext(screenshot, screenText, pkg = screenApp) else null
    }

    override fun onHide() {
        // Closing the overlay stops Sago, except when Android hides it because the screen is off
        // during a "Hey Sago" turn: voice comes first, and that turn carries on without the screen.
        val screenOn = context.getSystemService(PowerManager::class.java).isInteractive
        // Sago hid it itself to tap or open something: the short "Opening YouTube." still plays.
        if (!leaving && !(fromWake && !screenOn)) g.voice.cancel()
        leaving = false
        leaveJob?.cancel()
        leaveJob = null
        g.assistant.assistScreen = null
        g.voice.screenContext = null
        vm.screenContext = null
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        super.onHide()
    }

    override fun onDestroy() {
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        viewModelStore.clear()
        super.onDestroy()
    }

    private fun openApp() {
        startAssistantActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        hide()
    }

    /**
     * The camera picture was tapped: Sago opens on the RealSense screen. The turn carries on, since someone
     * tapping it to see more mustn't cut off the description the person is listening to.
     */
    private fun openCamera() {
        startAssistantActivity(
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_SHOW_CAMERA, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        leaving = true
        hide()
    }

    companion object {
        /** showSession() argument: the session was opened by "Hey Sago", maybe with the screen off. */
        const val EXTRA_WAKE = "dev.sago.app.WAKE"
    }
}
