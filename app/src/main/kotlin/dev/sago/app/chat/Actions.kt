package dev.sago.app.chat

import android.content.Context
import android.content.Intent
import android.util.Log
import dev.sago.app.device.Apps
import dev.sago.app.device.Command
import dev.sago.app.device.Direction
import dev.sago.app.device.Element
import dev.sago.app.device.Match
import dev.sago.app.device.NavAction
import dev.sago.app.device.Screen
import dev.sago.app.device.ScreenControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext

/**
 * Carries out a [Command] on the phone and says what happened in a few words. Opening apps needs
 * nothing; tapping, scrolling and typing need screen control, which the user turns on themselves.
 */
class Actions(
    private val context: Context,
    private val apps: Apps,
    /** Asks the model which numbered element of [outline] the user meant by [said]; null if none. */
    private val pick: suspend (said: String, outline: String) -> Int?,
) {
    private val _leave = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Sago is about to act on the screen: the overlay gets out of the way so the user sees it happen. */
    val leave: SharedFlow<Unit> = _leave.asSharedFlow()

    /** What to say, or null when [command] turned out not to be one after all (the model answers instead). */
    suspend fun run(command: Command, said: String): String? {
        val t0 = System.nanoTime()
        val reply = when (command) {
            is Command.Open -> open(command, said)
            is Command.SearchIn -> searchIn(command)
            is Command.Tap -> tap(command.target, said) ?: "I couldn't find ${command.target} on the screen."
            is Command.Type -> type(command)
            is Command.Scroll -> scroll(command.direction)
            is Command.Nav -> nav(command.action)
        }
        Log.i(TAG, "Action $command: ${reply ?: "not one; the model answers"} (%.0f ms)".format((System.nanoTime() - t0) / 1e6))
        return reply
    }

    private suspend fun open(c: Command.Open, said: String): String? {
        apps.settingsPage(c.name)?.let { action ->
            leaveScreen(wait = false)
            val label = if (Match.words(c.name).lastOrNull()?.startsWith("setting") == true) c.name else "${c.name} settings"
            return if (apps.openSettings(action)) "Opening $label." else "I couldn't open $label."
        }
        withContext(Dispatchers.IO) { apps.find(c.name) }?.let { app ->
            leaveScreen(wait = false)
            return if (apps.launch(app)) "Opening ${app.label}." else "I couldn't open ${app.label}."
        }
        // Not an app: maybe something on screen ("open the menu", "open the first video").
        if (ScreenControl.on) tap(c.name, said)?.let { return it }
        return if (c.strict) "I couldn't find an app called ${c.name}." else null
    }

    private suspend fun searchIn(c: Command.SearchIn): String {
        val app = withContext(Dispatchers.IO) { apps.find(c.app) } ?: return "I couldn't find ${c.app} on your phone."
        leaveScreen(wait = false)
        if (apps.search(app, c.query)) return "Searching ${app.label} for ${c.query}."
        return if (apps.launch(app)) "Opening ${app.label}. It didn't take a search from me, so you'll need to type ${c.query} there."
        else "I couldn't open ${app.label}."
    }

    /** Taps the element the user named; null if there is none like it. */
    private suspend fun tap(target: String, said: String): String? {
        val screen = readScreen() ?: return needControl()
        val element = find(target, said, screen) ?: return null
        // A home-screen widget lists four apps as one tappable thing: tap the one named, where it is.
        val part = element.parts.takeIf { it.size > 1 }?.let { parts -> Match.best(target, parts, threshold = 78) { it.first } }
            ?.takeIf { p -> dev.sago.app.device.Screen.sideBySide(p.second, element.parts.map { it.second }) }
        leaveScreen(wait = true)
        val ok = ScreenControl.tap(element, at = part?.second)
        val name = (part?.first ?: element.label.substringBefore(',')).take(SPOKEN_LABEL_CHARS)
        return if (ok) "Tapped $name." else "I couldn't tap $name."
    }

    private suspend fun find(target: String, said: String, screen: Screen): Element? {
        // Rules first: instant. The model, given the list, took the first video's channel icon for "the
        // second video" and voice search for "the search bar" on the phone.
        if (Screen.SEARCH_TARGET.matches(target)) screen.searchField()?.let { return it }
        screen.nth(target)?.let { return it }
        // By name: right whenever the user reads the label off the screen.
        Match.best(target, screen.elements.filter { it.clickable }) { it.label }?.let { return it }
        Match.best(target, screen.elements, threshold = 80) { it.label }?.let { return it }
        // "The second video", "the red one": the model reads the list and picks.
        if (screen.elements.isEmpty()) return null
        val n = pick(said, screen.outline(ids = true)) ?: return null
        return screen.elements.firstOrNull { it.n == n }
    }

    private suspend fun type(c: Command.Type): String {
        val screen = readScreen() ?: return needControl()
        val field = c.into?.let { into -> Match.best(into.removePrefix("the "), screen.elements.filter { it.editable }, threshold = 50) { it.label } }
        leaveScreen(wait = true)
        if (!ScreenControl.type(screen, c.text, field, c.submit)) return "I couldn't find a text box to type in."
        return if (c.submit) "Typed it and pressed enter." else "Typed it."
    }

    private suspend fun scroll(direction: Direction): String {
        val screen = readScreen() ?: return needControl()
        leaveScreen(wait = true)
        val word = direction.name.lowercase()
        return if (ScreenControl.scroll(screen, direction)) "Scrolled $word." else "I couldn't scroll $word here."
    }

    private suspend fun nav(action: NavAction): String {
        if (!ScreenControl.on) {
            // Home needs no screen control: it is just another app to open.
            if (action == NavAction.HOME) {
                leaveScreen(wait = false)
                context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return "Going home."
            }
            return needControl()
        }
        leaveScreen(wait = true)
        val ok = ScreenControl.nav(action)
        return when {
            !ok -> "I couldn't do that."
            else -> when (action) {
                NavAction.BACK -> "Going back."
                NavAction.HOME -> "Going home."
                NavAction.RECENTS -> "Here are your recent apps."
                NavAction.NOTIFICATIONS -> "Here are your notifications."
                NavAction.QUICK_SETTINGS -> "Here are your quick settings."
                NavAction.SCREENSHOT -> "Screenshot taken."
                NavAction.LOCK -> "Locking the phone."
            }
        }
    }

    private suspend fun readScreen(): Screen? = withContext(Dispatchers.Default) { ScreenControl.read(context.packageName) }

    /**
     * Screen control is off. Sago can't turn it on (Android leaves that to the user, rightly), so it
     * opens the page where the user can.
     */
    private fun needControl(): String {
        if (ScreenControl.on) return "I can't read what's on the screen right now."
        _leave.tryEmit(Unit)
        runCatching {
            context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return "To tap and scroll for you, I need screen control. I've opened Accessibility settings: turn on Sago there, then ask me again."
    }

    private suspend fun leaveScreen(wait: Boolean) {
        val listening = _leave.subscriptionCount.value > 0
        _leave.tryEmit(Unit)
        // The overlay animates away; act on the app once it is gone, so taps and swipes land on it.
        if (wait && listening) delay(LEAVE_MS)
    }

    private companion object {
        const val TAG = "Sago"
        const val LEAVE_MS = 350L
        const val SPOKEN_LABEL_CHARS = 40
    }
}
