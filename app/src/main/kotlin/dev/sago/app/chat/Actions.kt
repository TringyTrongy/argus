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
import dev.sago.app.device.Phone
import dev.sago.app.device.Radio
import dev.sago.app.device.Screen
import dev.sago.app.device.ScreenControl
import dev.sago.app.device.Spoken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    private val phone = Phone(context)
    private val _leave = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Sago is about to act on the screen: the overlay gets out of the way so the user sees it happen. */
    val leave: SharedFlow<Unit> = _leave.asSharedFlow()

    /** What to say, or null when [command] turned out not to be one after all (the model answers instead). */
    suspend fun run(command: Command, said: String): String? {
        val t0 = System.nanoTime()
        val reply = when (command) {
            is Command.Open -> open(command, said)
            is Command.SearchIn -> searchIn(command)
            is Command.Tap -> tap(command.target, said, if (command.play) "Playing" else "Tapped") ?: "I couldn't find ${command.target} on the screen."
            is Command.Play -> play(command)
            // A reminder is an alarm at that minute, not a timer: the OnePlus clock shows a timer's label as
            // "Start Timer Test" but keeps an alarm's, so it rings saying what it is for.
            is Command.Timer -> if (command.label != null && command.seconds in 60 until 86_400) {
                val at = java.time.LocalTime.now().plusSeconds(command.seconds.toLong() + 59).withSecond(0).withNano(0)
                if (phone.alarm(at, command.label)) "I'll remind you to ${command.label} in ${Spoken.say(command.seconds)}." else "I couldn't set a reminder: no clock app took it."
            } else when {
                !phone.timer(command.seconds, command.label) -> "I couldn't set a timer: no clock app took it."
                command.label != null -> "I'll remind you to ${command.label} in ${Spoken.say(command.seconds)}."
                else -> "Timer set for ${Spoken.say(command.seconds)}."
            }
            is Command.Alarm -> {
                val at = Spoken.resolve(command.time, java.time.LocalTime.now(), command.morning)
                val said = java.time.format.DateTimeFormatter.ofPattern("h:mm a", java.util.Locale.US).format(at)
                when {
                    !phone.alarm(at, command.label) -> "I couldn't set an alarm: no clock app took it."
                    command.label != null -> "I'll remind you to ${command.label} at $said."
                    else -> "Alarm set for $said."
                }
            }
            is Command.Cannot -> "I can't ${command.what} yet."
            is Command.Switch -> switch(command)
            is Command.Torch -> if (phone.torch(command.on)) "Flashlight ${if (command.on) "on" else "off"}." else "I couldn't reach the flashlight."
            is Command.Volume -> phone.volume(command.up, command.percent).let { pct ->
                when (command.up) {
                    true -> "Volume up, now $pct%."
                    false -> "Volume down, now $pct%."
                    null -> "Volume set to $pct%."
                }
            }
            is Command.Toggle -> toggle(command)
            Command.Battery -> phone.battery()
            is Command.Type -> type(command)
            is Command.Scroll -> scroll(command.direction)
            is Command.Nav -> nav(command.action)
        }
        // Not through format(): "at 64%" in a reply is not a format specifier.
        Log.i(TAG, "Action $command: ${reply ?: "not one; the model answers"} (${(System.nanoTime() - t0) / 1_000_000} ms)")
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
    private suspend fun tap(target: String, said: String, done: String = "Tapped"): String? {
        val screen = readScreen() ?: return needControl()
        val element = find(target, said, screen) ?: return null
        // A home-screen widget lists four apps as one tappable thing: tap the one named, where it is.
        val part = element.parts.takeIf { it.size > 1 }?.let { parts -> Match.best(target, parts, threshold = 78) { it.first } }
            ?.takeIf { p -> dev.sago.app.device.Screen.sideBySide(p.second, element.parts.map { it.second }) }
        leaveScreen(wait = true)
        val ok = ScreenControl.tap(element, at = part?.second)
        val name = spoken(part?.first ?: element.label)
        return if (ok) "$done $name." else "I couldn't tap $name."
    }

    /** Taps what is called [Command.Play.what] on screen, else finds it on YouTube and plays the top video. */
    private suspend fun play(c: Command.Play): String {
        if (ScreenControl.on) readScreen()?.let { screen ->
            (screen.nth(c.what) ?: Match.best(c.what, screen.elements.filter { it.clickable }, threshold = 85) { it.label })?.let { e ->
                leaveScreen(wait = true)
                val name = spoken(e.label)
                return if (ScreenControl.tap(e)) "Playing $name." else "I couldn't tap $name."
            }
        }
        val app = withContext(Dispatchers.IO) { apps.find("YouTube") } ?: return "I couldn't find YouTube on your phone."
        leaveScreen(wait = false)
        if (!apps.search(app, c.what)) return "I couldn't search YouTube for ${c.what}."
        if (!ScreenControl.on) return "Here's ${c.what} on YouTube."
        // The results take a moment to come in; then the top video is the first big item in the list.
        val first = withTimeoutOrNull(PLAY_WAIT_MS) {
            // Results for this search: the query is in the search box. Twice in a row, so a list still
            // filling in isn't tapped.
            var seen: String? = null
            var top: Element? = null
            while (top == null || top.label != seen) {
                seen = top?.label
                delay(POLL_MS)
                top = readScreen(leave = false)
                    ?.takeIf { s -> s.pkg == app.component.packageName && s.elements.any { it.label.contains(c.what, ignoreCase = true) } }
                    ?.nth("first video")
            }
            top
        } ?: return "Here's ${c.what} on YouTube."
        return if (ScreenControl.tap(first)) "Playing ${c.what} on YouTube." else "Here's ${c.what} on YouTube."
    }

    /**
     * Wi-Fi, Bluetooth, airplane mode: no app may switch them itself, so Sago opens their page and,
     * with screen control, flips the switch there and comes back.
     */
    private suspend fun toggle(c: Command.Toggle): String {
        val name = c.radio.spoken
        val state = if (c.on) "on" else "off"
        val page = when (c.radio) {
            Radio.WIFI -> android.provider.Settings.Panel.ACTION_WIFI
            Radio.BLUETOOTH -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
            Radio.AIRPLANE -> android.provider.Settings.ACTION_AIRPLANE_MODE_SETTINGS
        }
        leaveScreen(wait = false)
        if (!apps.openSettings(page)) return "I couldn't open the $name settings."
        if (!ScreenControl.on) return "Here are the $name settings: turn the switch $state there."
        // The page's own switch: the one named for it, else the first.
        val switch = withTimeoutOrNull(FIELD_WAIT_MS * 2) {
            var found: Element? = null
            while (found == null) {
                delay(POLL_MS)
                val s = readScreen(leave = false) ?: continue
                val switches = s.elements.filter { it.node.checkable }
                found = Match.best(name, switches, threshold = 60) { it.label } ?: switches.firstOrNull()
            }
            found
        } ?: return "Here are the $name settings; I couldn't find the switch, so turn it $state there."
        val already = switch.node.checked == c.on
        if (!already && !ScreenControl.tap(switch)) return "Here are the $name settings; I couldn't flip the switch."
        // Back to where the user was, once the switch has had a moment to move.
        delay(LEAVE_MS)
        ScreenControl.nav(NavAction.BACK)
        return if (already) "$name is already $state." else "${name.replaceFirstChar(Char::uppercase)} is $state."
    }

    /** "Turn on captions": a switch or button of that name on screen. Anything else isn't Sago's to switch. */
    private suspend fun switch(c: Command.Switch): String {
        val cannot = "I can't switch ${c.what} ${if (c.on) "on" else "off"} from here."
        if (!ScreenControl.on) return cannot
        val screen = readScreen() ?: return cannot
        val e = Match.best(c.what, screen.elements.filter { it.clickable || it.node.checkable }, threshold = 80) { it.label } ?: return cannot
        val name = spoken(e.label)
        if (e.node.checkable && e.node.checked == c.on) return "$name is already ${if (c.on) "on" else "off"}."
        leaveScreen(wait = true)
        return if (ScreenControl.tap(e)) "Tapped $name." else "I couldn't tap $name."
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
        var screen = readScreen() ?: return needControl()
        // Nothing to type in yet (YouTube's home has a search button, not a box): open the search first.
        if (screen.elements.none { it.editable }) {
            val search = screen.searchField() ?: return "I couldn't find a text box to type in."
            leaveScreen(wait = true)
            ScreenControl.tap(search)
            screen = withTimeoutOrNull(FIELD_WAIT_MS) {
                var s: Screen? = null
                while (s == null) {
                    delay(POLL_MS)
                    s = readScreen(leave = false)?.takeIf { r -> r.elements.any { it.editable } }
                }
                s
            } ?: return "I opened the search, but couldn't find a text box to type in."
        }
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

    /**
     * The app on screen. Sago's overlay covers the whole screen, and Android doesn't show screen control
     * the windows under a full-screen one ("tap the search bar" got "I can't read what's on the screen"
     * on the phone): so the overlay goes first, when it is up ([leave]).
     */
    /** A label as it is said: "Sponsored · 1 of 2 · 0:04" is "Sponsored", not "Sponsored times 1 of 2". */
    private fun spoken(label: String): String = label.replace(SEPARATORS, ", ").replace(UNSPOKEN, "").replace(Regex(" {2,}"), " ").substringBefore(',').trim().take(SPOKEN_LABEL_CHARS)

    private suspend fun readScreen(leave: Boolean = true): Screen? {
        val now = withContext(Dispatchers.Default) { ScreenControl.read(context.packageName) }
        if (now != null || !leave || _leave.subscriptionCount.value == 0) return now
        leaveScreen(wait = true)
        repeat(READ_TRIES) {
            withContext(Dispatchers.Default) { ScreenControl.read(context.packageName) }?.let { return it }
            delay(POLL_MS)
        }
        return null
    }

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
        const val READ_TRIES = 4
        const val POLL_MS = 250L
        /** How long YouTube's search results may take to show before Sago leaves them to the user. */
        const val PLAY_WAIT_MS = 5000L
        const val FIELD_WAIT_MS = 2000L
        val SEPARATORS = Regex("[·•|–—]")
        /** Emoji and brackets in titles ("1 A.M Study Session 📚 [lofi hip hop]"): the voice reads emoji out by name. */
        val UNSPOKEN = Regex("""[\p{So}\p{Sk}\x{FE0F}\x{200D}\[\]{}]""")
        const val SPOKEN_LABEL_CHARS = 40
    }
}
