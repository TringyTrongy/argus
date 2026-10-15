package dev.sago.app.device

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import dev.sago.app.graph
import dev.sago.app.ui.CommandBubbleWindow
import dev.sago.app.voice.ControlMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Screen control: lets Sago read what is on screen and tap, scroll and type there when the user
 * asks. Android only binds it after the user turns it on under Settings > Accessibility; Sago never
 * turns it on itself. It listens to no events: it reads the screen only during a turn that asks.
 */
class SagoAccessibilityService : AccessibilityService() {
    private var scope: CoroutineScope? = null
    /** Command mode's bubble, drawn as this service's overlay: no other permission needed. */
    var bubble: CommandBubbleWindow? = null
        private set

    override fun onServiceConnected() {
        instance = this
        connected.value = true
        Log.i("Sago", "Screen control is on")
        val graph = applicationContext.graph
        val window = CommandBubbleWindow(this, graph) {
            ControlMode.exit("the bubble was tapped")
            graph.voice.cancel()
        }
        bubble = window
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { s ->
            s.launch { ControlMode.active.collect { on -> if (on) window.show() else window.hide() } }
        }
    }

    private fun closeBubble() {
        scope?.cancel()
        scope = null
        bubble?.hide()
        bubble = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        closeBubble()
        instance = null
        connected.value = false
        Log.i("Sago", "Screen control is off")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        closeBubble()
        instance = null
        connected.value = false
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: SagoAccessibilityService? = null
            private set
        /** Whether the user has screen control turned on, for the settings row. */
        val connected = kotlinx.coroutines.flow.MutableStateFlow(false)
    }
}

object ScreenControl {
    private const val TAG = "Sago"
    private const val MAX_DEPTH = 60
    private const val MAX_NODES = 3000

    val on: Boolean get() = SagoAccessibilityService.instance != null

    /** Reads the app on screen. Null when screen control is off or nothing readable is showing. */
    fun read(ownPackage: String): Screen? {
        val service = SagoAccessibilityService.instance ?: return null
        val window = topWindow(service, ownPackage) ?: return null
        val root = window.root ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        val app = runCatching {
            val pm = service.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        var count = 0
        fun copy(n: AccessibilityNodeInfo, depth: Int): UiNode? {
            if (depth > MAX_DEPTH || ++count > MAX_NODES || !n.isVisibleToUser) return null
            val r = Rect().also { n.getBoundsInScreen(it) }
            val kids = (0 until n.childCount).mapNotNull { i -> n.getChild(i)?.let { copy(it, depth + 1) } }
            return UiNode(
                text = n.text?.toString(), desc = n.contentDescription?.toString(), hint = n.hintText?.toString(),
                cls = n.className?.toString().orEmpty(), clickable = n.isClickable, checkable = n.isCheckable, checked = n.isChecked,
                editable = n.isEditable, scrollable = n.isScrollable, password = n.isPassword, state = n.stateDescription?.toString(),
                id = n.viewIdResourceName?.substringAfter(":id/"),
                left = r.left, top = r.top, right = r.right, bottom = r.bottom, children = kids, handle = n,
            )
        }
        val tree = copy(root, 0) ?: return null
        return Screen.of(app, pkg, window.id, tree)
    }

    /**
     * The window the user is looking at: the topmost app window that isn't Sago's overlay, or the
     * notification shade when it covers the screen.
     */
    private fun topWindow(service: AccessibilityService, ownPackage: String): AccessibilityWindowInfo? {
        val full = service.resources.displayMetrics.let { it.widthPixels.toLong() * it.heightPixels }
        return service.windows.sortedByDescending { it.layer }.firstOrNull { w ->
            val pkg = w.root?.packageName?.toString() ?: return@firstOrNull false
            if (pkg == ownPackage) return@firstOrNull false
            val r = Rect().also { w.getBoundsInScreen(it) }
            when (w.type) {
                AccessibilityWindowInfo.TYPE_APPLICATION -> true
                AccessibilityWindowInfo.TYPE_SYSTEM -> r.width().toLong() * r.height() > full / 2
                else -> false
            }
        }.also { found ->
            if (found == null) Log.w(TAG, "No app window on screen: " + service.windows.joinToString { "${it.root?.packageName} type ${it.type} layer ${it.layer}" })
        }
    }

    /**
     * Taps [e]: through accessibility on it or the nearest tappable thing holding it, else a touch at
     * its centre. [at]: one labelled part inside it, touched where it is.
     */
    suspend fun tap(e: Element, at: UiNode? = null, finger: Boolean = false): Boolean {
        if (at != null) return touch((at.left + at.right) / 2f, (at.top + at.bottom) / 2f)
        // A touch, as a finger makes: Settings' search box opens its search only for one, not for a click.
        if (finger) return touch((e.node.left + e.node.right) / 2f, (e.node.top + e.node.bottom) / 2f)
        var n: AccessibilityNodeInfo? = e.node.handle as? AccessibilityNodeInfo
        var up = 0
        while (n != null && up < 6) {
            if (n.isClickable && n.isEnabled && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = n.parent
            up++
        }
        return touch((e.node.left + e.node.right) / 2f, (e.node.top + e.node.bottom) / 2f)
    }

    /** Scrolls the biggest scrolling area on screen, or swipes across the middle when nothing says it scrolls. */
    suspend fun scroll(screen: Screen, direction: Direction): Boolean {
        val target = screen.scrollables.maxByOrNull { it.area }?.handle as? AccessibilityNodeInfo
        if (target != null) {
            val wanted = when (direction) {
                Direction.DOWN -> AccessibilityAction.ACTION_SCROLL_DOWN
                Direction.UP -> AccessibilityAction.ACTION_SCROLL_UP
                Direction.LEFT -> AccessibilityAction.ACTION_SCROLL_LEFT
                Direction.RIGHT -> AccessibilityAction.ACTION_SCROLL_RIGHT
            }
            if (target.actionList.any { it.id == wanted.id } && target.performAction(wanted.id)) return true
            val fallback = if (direction == Direction.DOWN || direction == Direction.RIGHT) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (target.performAction(fallback)) return true
        }
        val service = SagoAccessibilityService.instance ?: return false
        val m = service.resources.displayMetrics
        val (w, h) = m.widthPixels.toFloat() to m.heightPixels.toFloat()
        return when (direction) {
            Direction.DOWN -> swipe(w / 2, h * 0.7f, w / 2, h * 0.3f)
            Direction.UP -> swipe(w / 2, h * 0.3f, w / 2, h * 0.7f)
            Direction.LEFT -> swipe(w * 0.2f, h / 2, w * 0.8f, h / 2)
            Direction.RIGHT -> swipe(w * 0.8f, h / 2, w * 0.2f, h / 2)
        }
    }

    /**
     * Puts [text] in [field] (or the focused or first text field) and, if [submit], presses the keyboard's
     * action key. [focusFirst]: the focused field before [field], for a box that a touch just opened.
     */
    fun type(screen: Screen, text: String, field: Element?, submit: Boolean, focusFirst: Boolean = false): Boolean {
        val service = SagoAccessibilityService.instance ?: return false
        val focused = service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable && it.packageName?.toString() == screen.pkg }
        val target = focused?.takeIf { focusFirst }
            ?: (field?.node?.handle as? AccessibilityNodeInfo)?.takeIf { it.isEditable }
            ?: focused
            ?: screen.elements.firstOrNull { it.editable }?.node?.handle as? AccessibilityNodeInfo
            ?: return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        if (submit) target.performAction(AccessibilityAction.ACTION_IME_ENTER.id)
        return true
    }

    fun nav(action: NavAction): Boolean {
        val service = SagoAccessibilityService.instance ?: return false
        return service.performGlobalAction(
            when (action) {
                NavAction.BACK -> AccessibilityService.GLOBAL_ACTION_BACK
                NavAction.HOME -> AccessibilityService.GLOBAL_ACTION_HOME
                NavAction.RECENTS -> AccessibilityService.GLOBAL_ACTION_RECENTS
                NavAction.NOTIFICATIONS -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                NavAction.QUICK_SETTINGS -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
                NavAction.SCREENSHOT -> AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT
                NavAction.LOCK -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            },
        )
    }

    /** A picture of [windowId] alone (not Sago's overlay), for questions about the screen. */
    suspend fun screenshot(windowId: Int): Bitmap? {
        val service = SagoAccessibilityService.instance ?: return null
        if (android.os.Build.VERSION.SDK_INT < 34) return null
        return withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                service.takeScreenshotOfWindow(
                    windowId, service.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val buffer = result.hardwareBuffer
                            val bitmap = runCatching { Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                            buffer.close()
                            if (cont.isActive) cont.resume(bitmap)
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "Window screenshot failed: $errorCode")
                            if (cont.isActive) cont.resume(null)
                        }
                    },
                )
            }
        }
    }

    private suspend fun touch(x: Float, y: Float): Boolean = gesture(Path().apply { moveTo(x, y) }, 60)

    private suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean = gesture(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, 350)

    private suspend fun gesture(path: Path, ms: Long): Boolean {
        val service = SagoAccessibilityService.instance ?: return false
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        // Sago's own touch goes through command mode's bubble to the app beneath.
        val bubble = service.bubble?.takeIf { it.showing }
        bubble?.let { withContext(Dispatchers.Main) { it.touchable(false) } }
        try {
            return dispatch(service, g, ms)
        } finally {
            bubble?.let { withContext(Dispatchers.Main + NonCancellable) { it.touchable(true) } }
        }
    }

    private suspend fun dispatch(service: AccessibilityService, g: GestureDescription, ms: Long): Boolean {
        return withTimeoutOrNull(ms + 2000) {
            suspendCancellableCoroutine { cont ->
                val sent = service.dispatchGesture(
                    g,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(d: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                        override fun onCancelled(d: GestureDescription?) { if (cont.isActive) cont.resume(false) }
                    },
                    null,
                )
                if (!sent && cont.isActive) cont.resume(false)
            }
        } ?: false
    }

    private const val SCREENSHOT_TIMEOUT_MS = 1500L
}
