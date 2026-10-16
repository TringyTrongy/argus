package dev.sago.app.assist

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.ScreenshotMonitor
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sago.app.R
import dev.sago.app.chat.Activity
import dev.sago.app.data.Speaker
import dev.sago.app.engine.EngineState
import dev.sago.app.ui.CameraMonitor
import dev.sago.app.ui.ConversationViewModel
import dev.sago.app.ui.Grille
import dev.sago.app.ui.grilleSize
import dev.sago.app.ui.monitorWidth
import dev.sago.app.ui.SideKey
import dev.sago.app.ui.StatusLamp
import dev.sago.app.ui.TalkKey
import dev.sago.app.ui.TypingRow
import dev.sago.app.ui.theme.answer
import dev.sago.app.voice.SpeechState
import dev.sago.app.voice.VoiceEvent
import dev.sago.app.voice.VoiceState
import kotlinx.coroutines.launch

/** The overlay: a sheet at the bottom of the screen, over the app the user is asking about. */
@Composable
fun AssistOverlay(
    vm: ConversationViewModel,
    screenAttached: Boolean,
    fromTurn: Int,
    onDismiss: () -> Unit,
    onOpenApp: () -> Unit,
    onOpenCamera: () -> Unit,
    micGranted: () -> Boolean,
) {
    val ui by vm.state.collectAsStateWithLifecycle()
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var typing by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }

    val notHeard = stringResource(R.string.not_heard)
    val voiceFailed = stringResource(R.string.voice_failed, "%s")
    val openForMic = stringResource(R.string.overlay_open_for_mic)
    val voiceUnavailable = stringResource(R.string.voice_loading)
    LaunchedEffect(Unit) {
        vm.voiceEvents.collect { e ->
            when (e) {
                VoiceEvent.NotHeard -> snackbar.showSnackbar(notHeard)
                is VoiceEvent.Failed -> snackbar.showSnackbar(voiceFailed.format(e.message))
            }
        }
    }

    val turns = ui.conversation.turns.drop(fromTurn)
    val question = if (ui.voice == VoiceState.LISTENING && ui.partial.isNotBlank()) ui.partial + "…"
    else turns.lastOrNull { it.speaker == Speaker.USER }?.text
    val answer = turns.lastOrNull { it.speaker == Speaker.SAGO }?.text?.let(dev.sago.app.chat.Formulas::forDisplay)
    val thinking = ui.activity != Activity.IDLE || ui.voice == VoiceState.THINKING || ui.voice == VoiceState.SPEAKING
    val live = ui.voice == VoiceState.LISTENING || ui.voice == VoiceState.SPEAKING
    val caption = when {
        ui.online -> stringResource(R.string.caption_online)
        ui.voice == VoiceState.LISTENING -> stringResource(R.string.caption_listening)
        ui.voice == VoiceState.SPEAKING -> stringResource(R.string.caption_speaking)
        thinking -> stringResource(R.string.caption_thinking)
        ui.engine is EngineState.Loading -> stringResource(R.string.caption_loading, (ui.engine as EngineState.Loading).model)
        ui.engine is EngineState.MissingModel -> stringResource(R.string.caption_missing)
        else -> stringResource(R.string.caption_ready)
    }

    Box(Modifier.fillMaxSize()) {
        // Tapping the dimmed app behind closes the overlay.
        Box(
            Modifier
                .fillMaxSize()
                .background(scheme.scrim.copy(alpha = 0.32f))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        )
        Surface(
            color = scheme.surface,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            shadowElevation = 6.dp,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
        ) {
            Column(Modifier.navigationBarsPadding().imePadding().padding(top = 8.dp)) {
                Row(
                    Modifier.fillMaxWidth().height(48.dp).padding(start = 10.dp, end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    StatusLamp(ui)
                    if (screenAttached) ScreenMark()
                }
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    // The camera's live picture beside the grille while Sago uses it (the grille is small here).
                    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Grille(ui.field, label = caption, level = if (live) vm.voiceLevel else null, pitch = 9.dp)
                        val width = monitorWidth(maxWidth, grilleSize(9.dp))
                        if (ui.camera && width != null) {
                            CameraMonitor(
                                onOpen = onOpenCamera,
                                width = width,
                                modifier = Modifier.align(Alignment.CenterEnd).padding(end = 12.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(caption, style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                ) {
                    if (question != null) Text(question, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                    else Text(stringResource(R.string.overlay_hint), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                    if (!answer.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(answer, style = MaterialTheme.typography.answer, color = scheme.onSurface)
                    }
                }
                if (typing) {
                    TypingRow(
                        draft = draft,
                        onDraft = { draft = it },
                        attached = null,
                        onRemoveImage = {},
                        onChoosePhoto = {},
                        onTakePhoto = {},
                        canSend = ui.engine is EngineState.Ready && !thinking && draft.isNotBlank(),
                        thinking = thinking,
                        onSend = {
                            vm.send(draft, null)
                            draft = ""
                        },
                        onStop = vm::stop,
                        onVoice = { typing = false },
                        showImageKey = false,
                    )
                } else {
                    Row(
                        Modifier.fillMaxWidth().height(120.dp).padding(horizontal = 32.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        SideKey(Icons.Outlined.Keyboard, stringResource(R.string.cd_type)) { typing = true }
                        TalkKey(
                            enabled = ui.engine is EngineState.Ready || thinking,
                            thinking = thinking,
                            listening = ui.voice == VoiceState.LISTENING,
                        ) {
                            when {
                                thinking -> vm.stop()
                                !micGranted() -> scope.launch { snackbar.showSnackbar(openForMic) }
                                ui.speech != SpeechState.Ready -> { vm.checkSpeech(); scope.launch { snackbar.showSnackbar(voiceUnavailable) } }
                                else -> vm.talk()
                            }
                        }
                        SideKey(Icons.AutoMirrored.Outlined.OpenInNew, stringResource(R.string.cd_open_app), onOpenApp)
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.TopCenter).padding(top = 48.dp))
    }
}

/** Says, every time, that Sago has the screen: the screenshot and its text go to the on-phone model only. */
@Composable
private fun ScreenMark() {
    Row(
        Modifier
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(8.dp))
            .heightIn(min = 32.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Outlined.ScreenshotMonitor, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.overlay_sees_screen), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}
