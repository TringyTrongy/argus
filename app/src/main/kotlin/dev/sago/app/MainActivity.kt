package dev.sago.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import dev.sago.app.engine.SagoService
import dev.sago.app.ui.ConversationScreen
import dev.sago.app.ui.ConversationViewModel
import dev.sago.app.ui.RealSenseScreen
import dev.sago.app.ui.SettingsScreen
import dev.sago.app.ui.SetupScreen
import dev.sago.app.ui.VoiceTrainingScreen
import dev.sago.app.ui.SharedInput
import dev.sago.app.ui.theme.SagoTheme

class MainActivity : ComponentActivity() {

    private val vm: ConversationViewModel by viewModels()
    private var shared by mutableStateOf<SharedInput?>(null)
    /** Set when the RealSense was just plugged in: the screen opens on its pictures. */
    private var camera by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        // The service holds the warm model; starting it also starts the load.
        SagoService.start(this)
        if (savedInstanceState == null) shared = sharedInput(intent)
        askForCamera(intent)
        if (savedInstanceState == null && cameraPlugged(intent)) camera = true

        setContent {
            SagoTheme {
                var settings by rememberSaveable { mutableStateOf(false) }
                var showCamera by rememberSaveable { mutableStateOf(false) }
                LaunchedEffect(camera) {
                    if (camera) showCamera = true
                    camera = false
                }
                var voice by rememberSaveable { mutableStateOf(false) }
                var setup by rememberSaveable { mutableStateOf(!vm.setupDone) }
                if (setup) {
                    SetupScreen(vm, onDone = {
                        vm.finishSetup()
                        setup = false
                    })
                } else if (showCamera) {
                    BackHandler { showCamera = false }
                    RealSenseScreen(onBack = { showCamera = false })
                } else if (settings && voice) {
                    BackHandler { voice = false }
                    VoiceTrainingScreen(onBack = { voice = false })
                } else if (settings) {
                    BackHandler { settings = false }
                    SettingsScreen(vm, onBack = { settings = false }, onSetup = { setup = true }, onVoice = { voice = true })
                } else {
                    ConversationScreen(
                        vm = vm,
                        shared = shared,
                        onSharedConsumed = { shared = null },
                        onOpenSettings = { settings = true },
                        onOpenCamera = { showCamera = true },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        sharedInput(intent)?.let { shared = it }
        askForCamera(intent)
        if (cameraPlugged(intent)) camera = true
    }

    /**
     * Open on the RealSense screen: the camera was plugged in and the user chose Sago for it (Android has
     * allowed it), or its small picture was tapped in the overlay.
     */
    private fun cameraPlugged(intent: Intent?): Boolean {
        if (intent?.getBooleanExtra(EXTRA_SHOW_CAMERA, false) == true) {
            intent.removeExtra(EXTRA_SHOW_CAMERA)
            return true
        }
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return false
        graph.realSense.refresh()
        return true
    }

    /** Sago was opened to get the camera permission ("what's in front of me?" without it): ask, once per request. */
    private fun askForCamera(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_ASK_CAMERA, false) != true) return
        intent.removeExtra(EXTRA_ASK_CAMERA)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    companion object {
        const val EXTRA_ASK_CAMERA = "dev.sago.app.ASK_CAMERA"
        const val EXTRA_SHOW_CAMERA = "dev.sago.app.SHOW_CAMERA"
    }

    private fun sharedInput(intent: Intent?): SharedInput? {
        if (intent?.action != Intent.ACTION_SEND) return null
        val image = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        return if (image == null && text.isNullOrBlank()) null else SharedInput(text, image)
    }
}
