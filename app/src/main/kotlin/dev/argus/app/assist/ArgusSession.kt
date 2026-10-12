package dev.argus.app.assist

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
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
import dev.argus.app.MainActivity
import dev.argus.app.chat.ScreenContext
import dev.argus.app.graph
import dev.argus.app.ui.ConversationViewModel
import dev.argus.app.ui.theme.ArgusTheme
import dev.argus.app.voice.VoiceState
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One power-button long press: an overlay over whatever is on screen. It starts listening at once,
 * and the first question asked here carries the screenshot and the on-screen text. Follow-ups build
 * on that answer: on the phone, resending the screen added ~300 tokens and ~0.5 s to every turn, and
 * the model answered even "Hello" with a description of the screen.
 */
class ArgusSession(context: Context) : VoiceInteractionSession(context), LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {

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
    @Volatile private var screenText: String? = null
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
        setViewTreeLifecycleOwner(this@ArgusSession)
        setViewTreeSavedStateRegistryOwner(this@ArgusSession)
        setViewTreeViewModelStoreOwner(this@ArgusSession)
        setContent {
            ArgusTheme {
                AssistOverlay(
                    vm = vm,
                    screenAttached = screenAttached.value,
                    fromTurn = startTurns.value,
                    onDismiss = ::hide,
                    onOpenApp = ::openApp,
                    micGranted = { context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
                )
            }
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        screenshot = null
        screenText = null
        screenAttached.value = false
        startTurns.value = g.store.current.value.turns.size
        val sent = AtomicBoolean(false)
        val provider = provider@{
            if (sent.get()) return@provider null
            ScreenContext(screenshot, screenText).takeIf { it.screenshot != null || it.text != null }?.also { sent.set(true) }
        }
        g.voice.screenContext = provider
        vm.screenContext = provider
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        g.engine.ensureLoaded()
        g.speech.ensureLoaded()
        // Voice first: listen straight away when everything is ready.
        val micOk = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micOk && g.voice.ready && g.voice.state.value == VoiceState.IDLE) g.voice.tap()
    }

    override fun onHandleAssist(state: AssistState) {
        screenText = ScreenText.from(state.assistStructure) ?: screenText
        screenAttached.value = screenshot != null || screenText != null
    }

    override fun onHandleScreenshot(bitmap: Bitmap?) {
        if (bitmap != null) screenshot = bitmap
        screenAttached.value = screenshot != null || screenText != null
    }

    override fun onHide() {
        g.voice.cancel()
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
}
