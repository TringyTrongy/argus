package dev.sago.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sago.app.R
import dev.sago.app.chat.Activity
import dev.sago.app.data.ConversationSummary
import dev.sago.app.data.Speaker
import dev.sago.app.data.Turn
import dev.sago.app.engine.EngineState
import dev.sago.app.settings.HistoryMode
import dev.sago.app.ui.theme.SagoTheme
import dev.sago.app.voice.SpeechState
import dev.sago.app.voice.VoiceEvent
import dev.sago.app.voice.VoiceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.UUID

/** Text or an image handed to Sago from another app's share sheet. */
data class SharedInput(val text: String?, val image: Uri?)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationScreen(
    vm: ConversationViewModel,
    shared: SharedInput?,
    onSharedConsumed: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenCamera: () -> Unit,
) {
    val ui by vm.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val history = ui.historyMode == HistoryMode.HISTORY

    var typing by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }
    var attached by rememberSaveable { mutableStateOf<Uri?>(null) }
    var expandedTurn by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(shared) {
        shared ?: return@LaunchedEffect
        shared.text?.let { draft = it }
        shared.image?.let { attached = it }
        typing = true
        onSharedConsumed()
    }

    val notHeard = stringResource(R.string.not_heard)
    val voiceMissing = stringResource(R.string.voice_missing)
    val voiceLoading = stringResource(R.string.voice_loading)
    val voiceFailed = stringResource(R.string.voice_failed, "%s")
    val micDenied = stringResource(R.string.mic_denied)

    LaunchedEffect(Unit) {
        vm.voiceEvents.collect { e ->
            when (e) {
                VoiceEvent.NotHeard -> snackbar.showSnackbar(notHeard)
                is VoiceEvent.Failed -> snackbar.showSnackbar(voiceFailed.format(e.message))
            }
        }
    }

    fun talk() {
        when (val sp = ui.speech) {
            is SpeechState.Missing -> { vm.checkSpeech(); scope.launch { snackbar.showSnackbar(voiceMissing) } }
            is SpeechState.Failed -> { vm.checkSpeech(); scope.launch { snackbar.showSnackbar(voiceFailed.format(sp.message)) } }
            SpeechState.Loading, SpeechState.Unloaded -> { vm.checkSpeech(); scope.launch { snackbar.showSnackbar(voiceLoading) } }
            SpeechState.Ready -> vm.talk()
        }
    }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) talk() else scope.launch { snackbar.showSnackbar(micDenied) }
    }
    val context = LocalContext.current
    fun onTalk() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) talk()
        else askMic.launch(Manifest.permission.RECORD_AUDIO)
    }
    val clearedText = stringResource(R.string.cleared)
    val deletedText = stringResource(R.string.deleted)
    val undoText = stringResource(R.string.undo)

    fun newConversation() {
        val old = vm.newConversation() ?: return
        expandedTurn = null
        if (!history) scope.launch {
            val r = snackbar.showSnackbar(clearedText, undoText, duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed) vm.undoClear(old) else vm.forget(old)
        }
    }

    fun delete(id: String) {
        val gone = vm.delete(id) ?: return
        scope.launch {
            val r = snackbar.showSnackbar(deletedText, undoText, duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed) vm.undoClear(gone) else vm.discard(gone)
        }
    }

    fun send() {
        if (ui.activity != Activity.IDLE) return
        val text = draft
        val image = attached
        if (text.isBlank() && image == null) return
        vm.send(text, image)
        draft = ""
        attached = null
        expandedTurn = null
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = history,
        drawerContent = {
            HistoryDrawer(
                summaries = ui.summaries,
                currentId = ui.conversation.id,
                onNew = { scope.launch { drawer.close() }; newConversation() },
                onOpen = { scope.launch { drawer.close() }; vm.open(it); expandedTurn = null },
                onDelete = ::delete,
            )
        },
    ) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surface,
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge) },
                    navigationIcon = {
                        if (history) IconButton(onClick = { scope.launch { drawer.open() } }) {
                            Icon(Icons.Outlined.Menu, stringResource(R.string.cd_conversations))
                        }
                    },
                    actions = {
                        StatusLamp(ui)
                        // The RealSense camera's pictures, one tap away.
                        IconButton(onClick = onOpenCamera) { Icon(Icons.Outlined.Videocam, stringResource(R.string.cd_realsense)) }
                        Overflow(
                            history = history,
                            onNew = ::newConversation,
                            onConversations = { scope.launch { drawer.open() } },
                            onSettings = onOpenSettings,
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        scrolledContainerColor = MaterialTheme.colorScheme.surface,
                    ),
                )
            },
        ) { pad ->
            Column(Modifier.fillMaxSize().padding(pad).imePadding()) {
                val list = rememberLazyListState()
                val turns = ui.conversation.turns
                // What the user is saying right now, as a pending row at the end of the scale.
                val listeningRow = if (ui.voice == VoiceState.LISTENING && ui.partial.isNotBlank()) {
                    remember(ui.partial) { Turn(id = "listening", speaker = Speaker.USER, text = ui.partial + "\u2026") }
                } else null
                // Follow new text at the bottom until the user drags up to read; reaching the end again resumes.
                var follow by remember { mutableStateOf(true) }
                LaunchedEffect(list) {
                    list.interactionSource.interactions.collect { if (it is DragInteraction.Start) follow = false }
                }
                LaunchedEffect(list) {
                    snapshotFlow { list.canScrollForward }.collect { more -> if (!more) follow = true }
                }
                val reading = !follow
                val compact = typing || reading

                Instrument(ui, compact, vm.voiceLevel, onOpenCamera)

                Box(Modifier.weight(1f).fillMaxWidth()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    when {
                        ui.engine is EngineState.MissingModel -> MissingModel(ui.modelsDir, vm::checkModel)
                        ui.engine is EngineState.Failed -> ModelFailed((ui.engine as EngineState.Failed).message, vm::checkModel)
                        turns.isEmpty() && listeningRow == null -> EmptyConversation(onTry = { vm.send(it, null) }, enabled = ui.engine is EngineState.Ready)
                        else -> LazyColumn(
                            state = list,
                            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 16.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            val latestAnswer = turns.indexOfLast { it.speaker == Speaker.SAGO }
                            itemsIndexed(turns, key = { _, t -> t.id }) { i, t ->
                                TurnRow(
                                    turn = t,
                                    latest = i == latestAnswer,
                                    expanded = expandedTurn == t.id,
                                    onToggle = { expandedTurn = if (expandedTurn == t.id) null else t.id },
                                )
                                if (i != turns.lastIndex || listeningRow != null) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                            listeningRow?.let { live -> item(key = "listening") { TurnRow(live, latest = false, expanded = false, onToggle = {}) } }
                        }
                    }
                }

                // Follow the conversation as it grows, unless the user has scrolled up to read.
                val lastText = turns.lastOrNull()?.text?.length ?: 0
                val rows = turns.size + if (listeningRow != null) 1 else 0
                // Also when the viewport changes, e.g. the keyboard opening.
                val viewport = list.layoutInfo.viewportSize.height
                LaunchedEffect(rows, lastText, ui.partial.length, viewport) {
                    if (rows > 0 && follow) {
                        list.scrollToItem(rows - 1)
                        list.scrollBy(1_000_000f) // to the end of a tall last item; clamps at the bottom
                    }
                }

                val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
                    if (uri != null) { attached = uri; typing = true }
                }
                var cameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }
                val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
                    if (ok) { attached = cameraUri; typing = true }
                }
                val launchCamera = {
                    val file = File(context.cacheDir, "camera/${UUID.randomUUID()}.jpg").apply { parentFile?.mkdirs() }
                    val uri = FileProvider.getUriForFile(context, "dev.sago.app.files", file)
                    cameraUri = uri
                    takePhoto.launch(uri)
                }
                val ready = ui.engine is EngineState.Ready
                val thinking = ui.activity != Activity.IDLE || ui.voice == VoiceState.THINKING || ui.voice == VoiceState.SPEAKING

                if (typing) {
                    TypingRow(
                        draft = draft,
                        onDraft = { draft = it },
                        attached = attached,
                        onRemoveImage = { attached = null },
                        onChoosePhoto = { pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        onTakePhoto = launchCamera,
                        canSend = ready && !thinking && (draft.isNotBlank() || attached != null),
                        thinking = thinking,
                        onSend = ::send,
                        onStop = vm::stop,
                        onVoice = { typing = false },
                    )
                } else {
                    KeyRow(
                        talkEnabled = ready,
                        thinking = thinking,
                        listening = ui.voice == VoiceState.LISTENING,
                        onTalk = ::onTalk,
                        onStop = vm::stop,
                        onType = { typing = true },
                        onChoosePhoto = { pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        onTakePhoto = launchCamera,
                    )
                }
            }
        }
    }
}

// ---- Top bar ---------------------------------------------------------------------------------

@Composable
internal fun StatusLamp(ui: UiState) {
    val scheme = MaterialTheme.colorScheme
    val text = if (ui.online && ui.camera) stringResource(R.string.status_online_camera)
    else if (ui.online) stringResource(R.string.status_online) else if (ui.camera) stringResource(R.string.status_camera) else when (val e = ui.engine) {
        is EngineState.Ready -> stringResource(R.string.status_ready, e.model.substringAfterLast(' '))
        is EngineState.Loading -> stringResource(R.string.status_loading)
        is EngineState.MissingModel -> stringResource(R.string.status_missing)
        is EngineState.Failed -> stringResource(R.string.status_failed)
        EngineState.Unloaded -> stringResource(R.string.status_loading)
        is EngineState.Paused -> stringResource(R.string.status_paused)
    }
    Row(
        Modifier.heightIn(min = 32.dp).padding(start = 10.dp, end = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(if (ui.online) scheme.tertiary else if (ui.camera) SagoTheme.colors.holeLit else SagoTheme.colors.lampOff),
        )
        // The camera's lamp is lit ink while the RealSense streams (green stays the internet's alone); a
        // second lamp when both are on.
        if (ui.online && ui.camera) {
            Box(
                Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(SagoTheme.colors.holeLit),
            )
        }
        Text(text, style = MaterialTheme.typography.labelMedium, color = if (ui.online || ui.camera) scheme.onSurface else scheme.onSurfaceVariant)
    }
}

@Composable
private fun Overflow(history: Boolean, onNew: () -> Unit, onConversations: () -> Unit, onSettings: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.cd_more)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.menu_new)) },
                leadingIcon = { Icon(Icons.Outlined.AddComment, null) },
                onClick = { open = false; onNew() },
            )
            if (history) DropdownMenuItem(
                text = { Text(stringResource(R.string.menu_conversations)) },
                leadingIcon = { Icon(Icons.Outlined.History, null) },
                onClick = { open = false; onConversations() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.menu_settings)) },
                leadingIcon = { Icon(Icons.Outlined.Settings, null) },
                onClick = { open = false; onSettings() },
            )
        }
    }
}

// ---- Instrument: the grille and its caption ----------------------------------------------------

@Composable
private fun Instrument(ui: UiState, compact: Boolean, voiceLevel: () -> Float, onOpenCamera: () -> Unit) {
    val live = ui.voice == VoiceState.LISTENING || ui.voice == VoiceState.SPEAKING
    val level = if (live) voiceLevel else null
    val caption = when {
        ui.online -> stringResource(R.string.caption_online)
        ui.voice == VoiceState.LISTENING -> stringResource(R.string.caption_listening)
        ui.voice == VoiceState.SPEAKING -> stringResource(R.string.caption_speaking)
        ui.voice == VoiceState.THINKING -> stringResource(R.string.caption_thinking)
        ui.activity == Activity.THINKING -> stringResource(R.string.caption_thinking)
        ui.engine is EngineState.Loading -> stringResource(R.string.caption_loading, (ui.engine as EngineState.Loading).model)
        ui.engine is EngineState.MissingModel -> stringResource(R.string.caption_missing)
        ui.engine is EngineState.Failed -> stringResource(R.string.caption_failed)
        ui.engine is EngineState.Paused -> stringResource(R.string.caption_paused, (ui.engine as EngineState.Paused).reason)
        else -> stringResource(R.string.caption_ready)
    }
    val label = stringResource(R.string.cd_voice_field, caption)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedVisibility(
            visible = !compact,
            enter = expandVertically(tween(300)) + fadeIn(tween(200, delayMillis = 100)),
            exit = shrinkVertically(tween(250)) + fadeOut(tween(120)),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(top = 4.dp, bottom = 10.dp)) {
                // Small while the camera picture shows beside it, so the picture covers no hole.
                val roomy = (ui.conversation.turns.isEmpty() || live) && !ui.camera
                val pitch by animateDpAsState(if (roomy) 14.dp else 9.dp, tween(300), label = "grille")
                BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Grille(ui.field, label = label, level = level, pitch = pitch)
                    val width = monitorWidth(maxWidth, grilleSize(9.dp))
                    FadingCameraMonitor(
                        ui.camera && width != null, onOpenCamera, width ?: MIN_MONITOR,
                        Modifier.align(Alignment.CenterEnd).padding(end = 12.dp),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(caption, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        AnimatedVisibility(visible = compact, enter = fadeIn(tween(200)), exit = fadeOut(tween(120))) {
            // While typing or reading, the camera picture rides at the end of the band at its smallest.
            Row(
                Modifier.fillMaxWidth().height(if (ui.camera) MIN_MONITOR * 3 / 4 + 8.dp else 28.dp).padding(horizontal = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GrilleBand(ui.field, Modifier.weight(1f), level = level)
                Text(caption, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                FadingCameraMonitor(ui.camera, onOpenCamera, MIN_MONITOR, Modifier)
            }
        }
    }
}

/** The camera's live picture, fading in and out with the camera. */
@Composable
private fun FadingCameraMonitor(visible: Boolean, onOpen: () -> Unit, width: Dp, modifier: Modifier) {
    AnimatedVisibility(visible = visible, modifier = modifier, enter = fadeIn(tween(200)), exit = fadeOut(tween(150))) {
        CameraMonitor(onOpen = onOpen, width = width)
    }
}

// ---- Keys ------------------------------------------------------------------------------------

@Composable
private fun KeyRow(
    talkEnabled: Boolean,
    thinking: Boolean,
    listening: Boolean,
    onTalk: () -> Unit,
    onStop: () -> Unit,
    onType: () -> Unit,
    onChoosePhoto: () -> Unit,
    onTakePhoto: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(128.dp).padding(horizontal = 32.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        SideKey(Icons.Outlined.Keyboard, stringResource(R.string.cd_type), onType)
        TalkKey(enabled = talkEnabled || thinking, thinking = thinking, listening = listening, onClick = if (thinking) onStop else onTalk)
        ImageKey(onChoosePhoto, onTakePhoto)
    }
}

@Composable
internal fun SideKey(icon: ImageVector, description: String, onClick: () -> Unit) {
    FilledTonalIconButton(onClick = onClick, modifier = Modifier.size(56.dp)) { Icon(icon, description) }
}

/** The one orange key. */
@Composable
internal fun TalkKey(enabled: Boolean, thinking: Boolean, listening: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    // While listening, a ring around the key says the mic is open; pressing again ends the turn.
    Box(
        Modifier.size(112.dp).then(
            if (listening) Modifier.border(2.dp, scheme.primary.copy(alpha = 0.5f), CircleShape) else Modifier,
        ),
        contentAlignment = Alignment.Center,
    ) { TalkKeyFace(enabled, thinking, onClick) }
}

@Composable
private fun TalkKeyFace(enabled: Boolean, thinking: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = if (enabled) scheme.primary else scheme.secondaryContainer,
        contentColor = if (enabled) scheme.onPrimary else scheme.onSurfaceVariant,
        modifier = Modifier.size(96.dp).shadow(if (enabled) 6.dp else 0.dp, CircleShape, ambientColor = Color.Black, spotColor = scheme.primary),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                if (thinking) Icons.Filled.Stop else Icons.Filled.Mic,
                stringResource(if (thinking) R.string.cd_stop else R.string.cd_talk),
                modifier = Modifier.size(36.dp),
            )
        }
    }
}

@Composable
private fun ImageKey(onChoosePhoto: () -> Unit, onTakePhoto: () -> Unit, small: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilledTonalIconButton(onClick = { open = true }, modifier = Modifier.size(if (small) 48.dp else 56.dp)) {
            Icon(Icons.Outlined.AddPhotoAlternate, stringResource(R.string.cd_add_image))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.menu_choose_photo)) },
                leadingIcon = { Icon(Icons.Outlined.PhotoLibrary, null) },
                onClick = { open = false; onChoosePhoto() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.menu_take_photo)) },
                leadingIcon = { Icon(Icons.Outlined.PhotoCamera, null) },
                onClick = { open = false; onTakePhoto() },
            )
        }
    }
}

@Composable
internal fun TypingRow(
    draft: String,
    onDraft: (String) -> Unit,
    attached: Uri?,
    onRemoveImage: () -> Unit,
    onChoosePhoto: () -> Unit,
    onTakePhoto: () -> Unit,
    canSend: Boolean,
    thinking: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onVoice: () -> Unit,
    showImageKey: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp)) {
        if (attached != null) AttachedImage(attached, onRemoveImage)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (showImageKey) ImageKey(onChoosePhoto, onTakePhoto, small = true)
            TextField(
                value = draft,
                onValueChange = onDraft,
                placeholder = { Text(stringResource(R.string.hint_ask)) },
                modifier = Modifier.weight(1f).heightIn(min = 56.dp).focusRequester(focus),
                shape = RoundedCornerShape(28.dp),
                maxLines = 5,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
                trailingIcon = {
                    IconButton(onClick = onVoice) { Icon(Icons.Filled.Mic, stringResource(R.string.cd_talk)) }
                },
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = scheme.surfaceContainer,
                    unfocusedContainerColor = scheme.surfaceContainer,
                    disabledContainerColor = scheme.surfaceContainer,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    cursorColor = scheme.primary,
                ),
            )
            IconButton(
                onClick = if (thinking) onStop else onSend,
                enabled = thinking || canSend,
                modifier = Modifier.size(56.dp),
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = scheme.primary,
                    contentColor = scheme.onPrimary,
                    disabledContainerColor = scheme.secondaryContainer,
                    disabledContentColor = scheme.onSurfaceVariant,
                ),
            ) {
                Icon(
                    if (thinking) Icons.Filled.Stop else Icons.Filled.ArrowUpward,
                    stringResource(if (thinking) R.string.cd_stop else R.string.cd_send),
                )
            }
        }
    }
}

@Composable
private fun AttachedImage(uri: Uri, onRemove: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val source = ImageDecoder.createSource(context.contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { d, info, _ ->
                    val s = minOf(1f, 240f / maxOf(info.size.width, info.size.height))
                    d.setTargetSize(maxOf(1, (info.size.width * s).toInt()), maxOf(1, (info.size.height * s).toInt()))
                }.asImageBitmap()
            }.getOrNull()
        }
    }
    Box(Modifier.padding(start = 56.dp, bottom = 8.dp)) {
        bitmap?.let {
            Image(
                it, stringResource(R.string.cd_shared_image),
                modifier = Modifier.height(96.dp).clip(RoundedCornerShape(10.dp)),
            )
        }
        IconButton(onClick = onRemove, modifier = Modifier.align(Alignment.TopEnd)) {
            Box(Modifier.size(28.dp).clip(CircleShape).background(MaterialTheme.colorScheme.inverseSurface), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Close, stringResource(R.string.cd_remove_image), tint = MaterialTheme.colorScheme.inverseOnSurface, modifier = Modifier.size(18.dp))
            }
        }
    }
}

// ---- Empty and model states --------------------------------------------------------------------

@Composable
private fun EmptyConversation(onTry: (String) -> Unit, enabled: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val tries = listOf(R.string.empty_try_1, R.string.empty_try_2, R.string.empty_try_3).map { stringResource(it) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(top = 28.dp)) {
        Text(stringResource(R.string.empty_title), style = MaterialTheme.typography.titleMedium, color = scheme.onSurface)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.empty_body), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        tries.forEach { t ->
            HorizontalDivider(color = scheme.outlineVariant)
            Text(
                t,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(enabled = enabled) { onTry(t.trim('“', '”')) }
                    .padding(vertical = 14.dp),
            )
        }
    }
}

@Composable
private fun MissingModel(dir: String, onCheck: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp).padding(top = 28.dp)) {
        Text(stringResource(R.string.missing_title), style = MaterialTheme.typography.titleMedium, color = scheme.onSurface)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.missing_body), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Code(dir.substringAfter("/emulated/0/"))
        Spacer(Modifier.height(8.dp))
        Code(stringResource(R.string.missing_files))
        Spacer(Modifier.height(16.dp))
        FilledTonalButton(onClick = onCheck) { Text(stringResource(R.string.check_again)) }
    }
}

@Composable
private fun ModelFailed(message: String, onRetry: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp).padding(top = 28.dp)) {
        Text(stringResource(R.string.failed_title), style = MaterialTheme.typography.titleMedium, color = scheme.onSurface)
        Spacer(Modifier.height(6.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        FilledTonalButton(onClick = onRetry) { Text(stringResource(R.string.check_again)) }
    }
}

/** A file path or name, set as code because it must be typed exactly. */
@Composable
private fun Code(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

// ---- History drawer ----------------------------------------------------------------------------

@Composable
private fun HistoryDrawer(
    summaries: List<ConversationSummary>,
    currentId: String,
    onNew: () -> Unit,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    ModalDrawerSheet(drawerContainerColor = scheme.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 12.dp).navigationBarsPadding()) {
            Spacer(Modifier.height(12.dp))
            NavigationDrawerItem(
                label = { Text(stringResource(R.string.menu_new)) },
                icon = { Icon(Icons.Filled.Add, null) },
                selected = false,
                onClick = onNew,
                colors = NavigationDrawerItemDefaults.colors(unselectedContainerColor = scheme.secondaryContainer),
            )
            Text(
                stringResource(R.string.saved_on_phone),
                style = MaterialTheme.typography.titleSmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 8.dp),
            )
            LazyColumn {
                itemsIndexed(summaries, key = { _, s -> s.id }) { _, s ->
                    NavigationDrawerItem(
                        label = {
                            Column {
                                Text(s.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(format.format(Date(s.updatedAt)), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                            }
                        },
                        selected = s.id == currentId,
                        onClick = { onOpen(s.id) },
                        badge = {
                            IconButton(onClick = { onDelete(s.id) }) {
                                Icon(Icons.Outlined.DeleteOutline, stringResource(R.string.delete), tint = scheme.onSurfaceVariant)
                            }
                        },
                        colors = NavigationDrawerItemDefaults.colors(selectedContainerColor = scheme.surfaceContainer),
                        modifier = Modifier.heightIn(min = 64.dp),
                    )
                }
            }
        }
    }
}
