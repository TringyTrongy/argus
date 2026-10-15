package dev.sago.app.ui

import android.content.Context
import android.graphics.PixelFormat
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.sago.app.AppGraph
import dev.sago.app.R
import dev.sago.app.data.Speaker
import dev.sago.app.data.TurnStatus
import dev.sago.app.ui.theme.SagoTheme
import dev.sago.app.voice.ControlMode
import dev.sago.app.voice.VoiceState
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** How the strip beside the puck reads: an instrument marking, what Sago is hearing, or what it said. */
private enum class Line { MARK, HEARD, SAID }

/**
 * Command mode's stand-in for the overlay: a 56 dp puck with the grille in miniature, at the edge of
 * the screen, and beside it a strip with what Sago hears and its last reply. The app underneath stays
 * in reach. Tapping the puck leaves command mode; dragging it moves it up or down.
 */
@Composable
fun CommandBubble(graph: AppGraph, onLeave: () -> Unit, onDrag: (Float) -> Unit) {
    val voice by graph.voice.state.collectAsState()
    val partial by graph.voice.partial.collectAsState()
    val calls by graph.network.activeCalls.collectAsState()
    val conversation by graph.store.current.collectAsState()
    val since = ControlMode.since
    val asked = conversation.turns.lastOrNull { it.speaker == Speaker.USER && it.atMillis >= since }
    val reply = conversation.turns.lastOrNull { it.speaker == Speaker.SAGO && it.atMillis >= since && it.status == TurnStatus.DONE && it.text.isNotBlank() }

    // A reply stays up a few seconds, long enough to read once; the strip then gives way to the app.
    var said by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(reply?.id) {
        said = reply?.text ?: return@LaunchedEffect
        delay(REPLY_SHOWN_MS)
        said = null
    }
    var entering by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(MARK_SHOWN_MS)
        entering = false
    }
    val field = when {
        calls > 0 -> FieldState.ONLINE
        voice == VoiceState.LISTENING -> FieldState.LISTENING
        voice == VoiceState.SPEAKING -> FieldState.SPEAKING
        voice == VoiceState.THINKING -> FieldState.THINKING
        else -> FieldState.IDLE
    }
    val mark = stringResource(R.string.command_mode_mark)
    val line: Pair<Line, String>? = when {
        voice == VoiceState.LISTENING && partial.isNotBlank() -> Line.HEARD to "$partial…"
        voice == VoiceState.THINKING && asked != null && said == null -> Line.HEARD to asked.text
        said != null -> Line.SAID to said!!
        entering -> Line.MARK to mark
        else -> null
    }
    val state = when (field) {
        FieldState.LISTENING -> stringResource(R.string.caption_listening)
        FieldState.SPEAKING -> stringResource(R.string.caption_speaking)
        FieldState.ONLINE -> stringResource(R.string.caption_online)
        else -> stringResource(R.string.caption_thinking)
    }
    val scheme = MaterialTheme.colorScheme

    Row(
        // Room for the shadows: the window is only as big as what it holds.
        Modifier.padding(SHADOW_ROOM),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (line != null) {
            Surface(
                color = scheme.surfaceContainerLow,
                shape = RoundedCornerShape(22.dp),
                shadowElevation = 4.dp,
                modifier = Modifier.widthIn(max = 236.dp).semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                val (kind, text) = line
                Text(
                    text,
                    style = if (kind == Line.HEARD) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.labelLarge,
                    color = if (kind == Line.SAID) scheme.onSurface else scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }
        val leave = stringResource(R.string.cd_leave_command_mode)
        val described = stringResource(R.string.cd_command_mode_state, state)
        // The talk key's listening ring, 2 dp of half orange a little outside the puck.
        Box(
            Modifier
                .size(68.dp)
                .then(if (field == FieldState.LISTENING) Modifier.border(2.dp, scheme.primary.copy(alpha = 0.5f), CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                color = scheme.surfaceContainerLow,
                shape = CircleShape,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .size(56.dp)
                    .semantics {
                        contentDescription = described
                        role = Role.Button
                    }
                    .pointerInput(Unit) { detectVerticalDragGestures { _, dy -> onDrag(dy) } }
                    .clickable(onClickLabel = leave, onClick = onLeave),
            ) {
                Box(contentAlignment = Alignment.Center) { GrilleBadge(field, level = if (field == FieldState.LISTENING || field == FieldState.SPEAKING) graph.voice::level else null) }
            }
        }
    }
}

private val SHADOW_ROOM = 8.dp
private const val REPLY_SHOWN_MS = 4000L
private const val MARK_SHOWN_MS = 2500L

/**
 * The bubble's window: an accessibility overlay, which screen control may draw without any other
 * permission, at the right edge about a third of the way down. Only the bubble itself takes touches;
 * the app around it works as usual.
 */
class CommandBubbleWindow(private val context: Context, private val graph: AppGraph, private val onLeave: () -> Unit) :
    LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry
    override val viewModelStore = ViewModelStore()

    private val windows = context.getSystemService(WindowManager::class.java)
    private var view: ComposeView? = null
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.END
        val m = context.resources.displayMetrics
        x = (4 * m.density).roundToInt()
        y = (m.heightPixels * 0.34f).roundToInt()
    }

    init {
        savedState.performRestore(Bundle())
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
    }

    val showing: Boolean get() = view != null

    /** Main thread. */
    fun show() {
        if (view != null) return
        val v = ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@CommandBubbleWindow)
            setViewTreeSavedStateRegistryOwner(this@CommandBubbleWindow)
            setViewTreeViewModelStoreOwner(this@CommandBubbleWindow)
            setContent { SagoTheme { CommandBubble(graph, onLeave, ::drag) } }
        }
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        windows.addView(v, params)
        view = v
    }

    /** Main thread. */
    fun hide() {
        val v = view ?: return
        view = null
        runCatching { windows.removeView(v) }
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
    }

    /**
     * Lets touches through while Sago touches the screen itself: a tap of its own landing on the bubble
     * would leave command mode instead of reaching the app. Main thread.
     */
    fun touchable(on: Boolean) {
        val v = view ?: return
        params.flags = if (on) params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv() else params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { windows.updateViewLayout(v, params) }
    }

    private fun drag(dy: Float) {
        val v = view ?: return
        val max = context.resources.displayMetrics.heightPixels - v.height
        params.y = (params.y + dy.roundToInt()).coerceIn(0, max.coerceAtLeast(0))
        runCatching { windows.updateViewLayout(v, params) }
    }
}
