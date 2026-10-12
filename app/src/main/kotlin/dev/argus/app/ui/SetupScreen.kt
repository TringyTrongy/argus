package dev.argus.app.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.argus.app.R
import dev.argus.app.engine.EngineState
import dev.argus.app.voice.SpeechState
import dev.argus.app.voice.WakeState

/**
 * First run: one checklist. Microphone and model are needed; the rest make Argus hands-free.
 * Each row re-checks itself when the user comes back from a system screen.
 */
@Composable
fun SetupScreen(vm: ConversationViewModel, onDone: () -> Unit) {
    val ui by vm.state.collectAsStateWithLifecycle()
    val importing by vm.importProgress.collectAsStateWithLifecycle()
    val downloading by vm.speechDownload.collectAsStateWithLifecycle()
    val wakeOn by vm.wakeWordEnabled.collectAsStateWithLifecycle()
    val wakeState by vm.wakeState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme

    // Bumped on resume so permission and role checks re-run after a trip to Settings.
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++; vm.checkModel(); vm.checkSpeech() }
    fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    val mic = remember(tick) { granted(Manifest.permission.RECORD_AUDIO) }
    val notifications = remember(tick) { granted(Manifest.permission.POST_NOTIFICATIONS) }
    val assistant = remember(tick) { context.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT) }
    val model = ui.engine !is EngineState.MissingModel
    val speech = ui.speech !is SpeechState.Missing
    val asrOnlyMissing = (ui.speech as? SpeechState.Missing)?.what?.all { it.startsWith("moonshine") } == true

    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val pickModel = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::importModel) }

    Column(Modifier.fillMaxSize().background(scheme.surface).statusBarsPadding().navigationBarsPadding()) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 16.dp)) {
            Text(stringResource(R.string.setup_title), style = MaterialTheme.typography.headlineMedium, color = scheme.onSurface)
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.setup_intro), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        }
        HorizontalDivider(color = scheme.outlineVariant)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            Step(
                done = mic, title = stringResource(R.string.setup_mic),
                detail = stringResource(if (mic) R.string.setup_mic_done else R.string.setup_mic_todo),
            ) { if (!mic) OutlinedButton(onClick = { askMic.launch(Manifest.permission.RECORD_AUDIO) }) { Text(stringResource(R.string.setup_allow)) } }

            Step(
                done = model, title = stringResource(R.string.setup_model),
                detail = when {
                    importing != null -> stringResource(R.string.setup_model_importing)
                    model -> stringResource(R.string.setup_model_done, (ui.engine as? EngineState.Ready)?.model ?: (ui.engine as? EngineState.Loading)?.model ?: "Gemma 4")
                    else -> stringResource(R.string.setup_model_todo)
                },
                progress = importing,
            ) { if (!model && importing == null) FilledTonalButton(onClick = { pickModel.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.setup_choose_file)) } }

            Step(
                done = notifications, optional = true, title = stringResource(R.string.setup_notifications),
                detail = stringResource(R.string.setup_notifications_detail),
            ) { if (!notifications) OutlinedButton(onClick = { askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text(stringResource(R.string.setup_allow)) } }

            Step(
                done = speech, optional = true, title = stringResource(R.string.setup_speech),
                detail = when {
                    downloading != null -> stringResource(R.string.setup_speech_downloading)
                    speech -> stringResource(R.string.setup_speech_done)
                    asrOnlyMissing -> stringResource(R.string.setup_speech_asr)
                    else -> stringResource(R.string.setup_speech_push)
                },
                progress = downloading,
            ) { if (asrOnlyMissing && downloading == null) OutlinedButton(onClick = vm::downloadSpeech) { Text(stringResource(R.string.setup_download)) } }

            Step(
                done = assistant, optional = true, title = stringResource(R.string.setup_assistant),
                detail = stringResource(R.string.setup_assistant_detail),
            ) { if (!assistant) OutlinedButton(onClick = { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }) { Text(stringResource(R.string.setup_open)) } }

            Step(
                done = wakeOn && wakeState == WakeState.LISTENING, optional = true, title = stringResource(R.string.setup_wake),
                detail = when {
                    wakeState == WakeState.MISSING_MODEL && wakeOn -> stringResource(R.string.setup_wake_missing)
                    !assistant -> stringResource(R.string.setup_wake_needs_assistant)
                    else -> stringResource(R.string.setup_wake_detail)
                },
            ) { Switch(checked = wakeOn, onCheckedChange = vm::setWakeWord, enabled = mic) }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Ink, not orange: the orange is reserved for the talk key.
            TextButton(
                onClick = onDone,
                modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = scheme.onSurface),
            ) { Text(stringResource(R.string.setup_skip)) }
            Button(
                onClick = onDone,
                enabled = mic && model,
                modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = scheme.onSurface, contentColor = scheme.surface),
            ) { Text(stringResource(R.string.setup_start)) }
        }
    }
}

@Composable
private fun Step(
    done: Boolean,
    title: String,
    detail: String,
    optional: Boolean = false,
    progress: Float? = null,
    action: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            // Filled when done, a ring when still to do.
            Box(Modifier.width(20.dp), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(12.dp).then(
                        if (done) Modifier.background(scheme.onSurface, CircleShape) else Modifier.border(2.dp, scheme.outline, CircleShape),
                    ),
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                // One text, so a long title and its "optional" tag wrap together instead of squeezing the tag.
                val tag = stringResource(R.string.setup_optional)
                val label = MaterialTheme.typography.labelSmall
                Text(
                    buildAnnotatedString {
                        append(title)
                        if (optional) {
                            append("  ")
                            withStyle(SpanStyle(fontSize = label.fontSize, fontWeight = label.fontWeight, color = scheme.onSurfaceVariant)) { append(tag) }
                        }
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = scheme.onSurface,
                )
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) }
            }
            Spacer(Modifier.width(12.dp))
            action()
        }
        HorizontalDivider(color = scheme.outlineVariant)
    }
}
