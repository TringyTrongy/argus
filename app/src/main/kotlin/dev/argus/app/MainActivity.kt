package dev.argus.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import dev.argus.app.engine.ArgusService
import dev.argus.app.ui.ConversationScreen
import dev.argus.app.ui.ConversationViewModel
import dev.argus.app.ui.SettingsScreen
import dev.argus.app.ui.SetupScreen
import dev.argus.app.ui.SharedInput
import dev.argus.app.ui.theme.ArgusTheme

class MainActivity : ComponentActivity() {

    private val vm: ConversationViewModel by viewModels()
    private var shared by mutableStateOf<SharedInput?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        // The service holds the warm model; starting it also starts the load.
        ArgusService.start(this)
        if (savedInstanceState == null) shared = sharedInput(intent)

        setContent {
            ArgusTheme {
                var settings by rememberSaveable { mutableStateOf(false) }
                var setup by rememberSaveable { mutableStateOf(!vm.setupDone) }
                if (setup) {
                    SetupScreen(vm, onDone = {
                        vm.finishSetup()
                        setup = false
                    })
                } else if (settings) {
                    BackHandler { settings = false }
                    SettingsScreen(vm, onBack = { settings = false }, onSetup = { setup = true })
                } else {
                    ConversationScreen(
                        vm = vm,
                        shared = shared,
                        onSharedConsumed = { shared = null },
                        onOpenSettings = { settings = true },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        sharedInput(intent)?.let { shared = it }
    }

    private fun sharedInput(intent: Intent?): SharedInput? {
        if (intent?.action != Intent.ACTION_SEND) return null
        val image = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        return if (image == null && text.isNullOrBlank()) null else SharedInput(text, image)
    }
}
