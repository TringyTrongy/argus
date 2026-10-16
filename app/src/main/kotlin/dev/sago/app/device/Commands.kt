package dev.sago.app.device

import kotlin.math.max
import kotlin.math.min

/** Something to do on the phone rather than a question for the model. */
sealed interface Command {
    /** [strict]: "open X" names an app for sure; "go to X" may be a question ("go to bed"), so no match means no command. */
    data class Open(val name: String, val strict: Boolean) : Command
    /**
     * In an app the user named: "search YouTube for cats", "open YouTube and search for cats". [sure]: the
     * name is an app for certain. Otherwise ("find hotels in Paris") it may be no app at all, and then
     * it means [otherwise]: a search of the app on screen for the whole thing, or (null) a question.
     */
    data class SearchIn(val app: String, val query: String, val sure: Boolean = true, val otherwise: Command? = null) : Command
    /**
     * In the app on screen. [sure]: the user said so ("here", "in this app", the keyword, or "and search
     * for…" after another step); a bare "search for cats" is a search there only if an app is on screen,
     * else a question for the model.
     */
    data class SearchHere(val query: String, val sure: Boolean) : Command
    /** Several things in a row: "open Settings and turn on Bluetooth", "search for lofi and play the second one". */
    data class Steps(val steps: List<Command>) : Command
    /** After the [Commands.KEYWORD], words no rule knows ("like this video"): the model turns them into commands. */
    data class Unclear(val text: String) : Command
    /**
     * "Show me my subscriptions", after the keyword or another step: an app or settings page by that name,
     * else the thing on screen by that name, else a search of the app on screen.
     */
    data class Show(val what: String) : Command
    /** [play]: "play the second video", said back as "Playing", not "Tapped". */
    data class Tap(val target: String, val play: Boolean = false) : Command
    /** "Play despacito": the thing on screen by that name if there is one, else a YouTube search. */
    data class Play(val what: String) : Command
    data class Type(val text: String, val into: String?, val submit: Boolean) : Command
    data class Scroll(val direction: Direction) : Command
    data class Nav(val action: NavAction) : Command
    /** "Set a timer for 5 minutes". */
    data class Timer(val seconds: Int, val label: String? = null) : Command
    /** "Set an alarm for 6:30", "wake me up at 7": [morning] when it can only mean the morning. */
    data class Alarm(val time: Spoken.Time, val morning: Boolean, val label: String? = null) : Command
    /** Something Sago can't do on the phone yet (calls, messages): said so, not left to the model to pretend. */
    data class Cannot(val what: String) : Command
    /** "Turn on captions": a switch on screen by that name; "turn on the lights" is not one Sago has. */
    data class Switch(val what: String, val on: Boolean) : Command
    data class Torch(val on: Boolean) : Command
    /** A step [up] or down, or a [percent] of the full volume. */
    data class Volume(val up: Boolean? = null, val percent: Int? = null) : Command
    /** "Turn on Bluetooth": Android lets no app switch these itself, so Sago flips the switch on their settings page. */
    data class Toggle(val radio: Radio, val on: Boolean) : Command
    data object Battery : Command
    /** Command mode on or off ([dev.sago.app.voice.ControlMode]). */
    data class Control(val on: Boolean) : Command
}

enum class Radio(val spoken: String) { WIFI("Wi-Fi"), BLUETOOTH("Bluetooth"), AIRPLANE("airplane mode") }

enum class Direction { UP, DOWN, LEFT, RIGHT }

enum class NavAction { BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, SCREENSHOT, LOCK }

/**
 * Turns a transcript into a [Command] when it is one, by rules: they take well under a millisecond,
 * where asking the model costs a second and gets "open YouTube" wrong now and then.
 */
object Commands {
    private val I = RegexOption.IGNORE_CASE
    private const val POLITE = """(please,?\s+|kindly\s+|can you\s+|could you\s+|would you\s+|will you\s+|i want you to\s+|i'd like you to\s+|go ahead and\s+|just\s+)*"""
    private val LEAD = Regex("""^\s*((hey|hi|okay|ok)[,.]?\s+)?(sago[,.!]?\s+)?((ok(ay)?|so|alright|actually|first|firstly|like(?=,))[,.]?\s+)*$POLITE((and then|and also|and|then|now|next|also|after that)[,.]?\s+)*$POLITE""", I)
    private val TAIL = Regex("""([,\s]+(for me|please|now|right now|quickly|first))*[\s,]*[.!?]*\s*$""", I)
    /** "Open YouTube and, um, search for, lo-fi songs": the speaker's pauses, as the transcript writes them. */
    private val FILLER = Regex(""",?\s*\b(?:um+|uh+|uhm+|erm+|hmm+)\b[,.]?(?=\s|$)""", I)
    private val PAUSE_AFTER_FOR = Regex("""\b(for|search|type|then|and|also|now|first|play|open),\s+""", I)
    /** "Search, search for lofi songs": a word said twice as the speaker starts again. */
    private val STUTTER = Regex("""\b(search|open|play|type|tap|find|go|show|turn|scroll)[,.]?\s+\1\b""", I)
    /**
     * "Tap water or RO water, which is better?", "WhatsApp backup is stuck, what should I do?": a
     * question at the end makes the whole of it a question, however it begins.
     */
    private val QUESTION_TAIL = Regex("""[,;.]\s+(?:so\s+|but\s+|and\s+)?(?:how|what|what's|which|why|when|where|who|is it|is this|is that|is there|are they|are there|are these|should i|shall i|do i|does it|does this|can i|can it|will it|how's|time complexity)\b""", I)
    /** App names as speech-to-text splits them. */
    private val SPOKEN_NAMES = listOf(
        Regex("""\byou tube\b""", I) to "YouTube",
        Regex("""\b(whats|what's|what s) app\b""", I) to "WhatsApp",
        Regex("""\binsta gram\b""", I) to "Instagram",
        Regex("""\bface book\b""", I) to "Facebook",
        Regex("""\bflip ?cart\b""", I) to "Flipkart",
        Regex("""\bg mail\b""", I) to "Gmail",
    )

    /**
     * Said first, it makes what follows a thing to do on the phone, never a question: no answer from the
     * model and no web search. "Hey Sago, command, search lofi songs" searches the app on screen.
     */
    const val KEYWORD = "command"
    /**
     * The keyword with a pause after it, or straight before something to do: "command prompt keeps
     * closing" and "commands to check the Java version" are questions about commands.
     */
    private val KEYWORD_LEAD = Regex("""^${KEYWORD}s?(?: mode)?(?:[,.:;!]\s*|\s+(?=(?:$VERBS)\b)|$)""", I)
    /**
     * "And search for cats", "then play the first one": the rest of something already being done, so a
     * bare search is in the app on screen.
     */
    private val CONTINUES = Regex("""^\s*((hey|hi|okay|ok)[,.]?\s+)?(sago[,.!]?\s+)?((ok(ay)?|so|alright)[,.]?\s+)?(and then|and also|and|then|now|next|also|after that)\b""", I)

    private val BACK = Regex("""^((go|navigate|move|take me) )?back( a page| one page| a screen| one screen)?$|^((go|take me) )?(back )?to the (previous|last) (page|screen)$|^(the )?previous (page|screen)$|^(press|tap|hit|click) (the )?back( button)?$""", I)
    /** "Go back to the home screen" said nothing but "Going back to the home screen." on the phone: the model's words, nothing done. */
    // "Leave it" is "never mind", not "leave this app".
    private val HOME = Regex("""^(go|head|take me|get me|bring me|return|navigate|switch)( back)?( to)?( the)? home( screen)?$|^(the )?home( screen)?$|^(press|tap|hit|click) (the )?home( button)?$|^(close|exit|quit) (this|the|this app|the app|it|the current app)$|^leave (this app|the app|the current app)$|^minimi[sz]e (this|it|the app)$""", I)
    private val RECENTS = Regex("""^(show|open)( me)? (my |the )?recent( apps| applications|s)?$|^(switch|change) apps$""", I)
    private val NOTIFICATIONS = Regex("""^(show|open|pull down|check)( me)? (my |the )?notifications?( shade| panel)?$""", I)
    private val QUICK = Regex("""^(open|show|pull down) (the )?quick settings( panel)?$""", I)
    private val SCREENSHOT = Regex("""^(take|grab|capture) a screen ?shot( of (this|the screen|my screen))?$|^screen ?shot( this)?$""", I)
    private val LOCK = Regex("""^lock (the |my )?(screen|phone|device)$""", I)

    private val SCROLL = Regex("""^(scroll|swipe|move|go|page)( the page| it)? (up|down|left|right)( a bit| a little| a little bit| a lot| more| slowly| all the way| to the (top|bottom))?$""", I)
    private val TAP = Regex("""^(click|tap|press|hit|select|choose|touch|push)( on| at)? (.+)$""", I)
    /**
     * Not a thing to tap: "hit me with a fun fact", "choose between Kotlin and Flutter", "touch screen not
     * working". A button's name is a few words, unless it is "the second video in the list".
     */
    private val NOT_TAP = Regex("""^(release|me|us|you|between|wisely)\b|\b(is|are|was|were|isn't|not|which)\b""", I)
    private val PLACE = Regex("""\b(first|second|third|fourth|fifth|last|top|next|1st|2nd|3rd|4th|5th)\s+(video|result|item|one|song|post|link|option|row|card|track|episode)""", I)
    private const val MAX_TAP_WORDS = 5
    /** "Open the search bar": tap it, not "search the app called 'the' for 'bar'". */
    private val SEARCH_BAR = Regex("""^(?:open|tap|click|press|select)(?: on)? (?:the )?search(?: bar| box| field| icon| button)?$""", I)
    private val TYPE = Regex("""^type (.+?)(?: (?:in|into|in the|into the|on the) (.+?))?((?:,| and(?: then)?| then) (?:press |hit |tap |click )?(?:enter|search|send|submit|go))?$""", I)
    /** "Type 2 diabetes", "types of", "type inference", "can you type in Tamil": not typing. */
    private val NOT_TYPING = Regex("""^types?\s+(?:(?:of|one|two|in|with|faster|fast|without|safety|inference|casting|script|system|checker|checking)\b|\d|ii?(?=\s|$))""", I)
    /** Ways to ask for a search; "find out", "show me how to" ask for an answer instead. */
    private const val FIND = """(?:search(?: up)?(?: for| about)?|look(?: up| for)|find(?! out\b)(?: me)?|pull up|bring up|show me(?! how\b| what\b| why\b| where\b| when\b| the way\b)|get me)"""
    /** After "open YouTube and": the searching words only ("open YouTube and show me my subscriptions" is two steps). */
    private const val OPEN_FIND = """(?:search(?: up)?(?: for| about)?|look(?: up| for)|find(?! out\b)(?: me)?)(?! (?:bar|box|field|icon|button)\b)"""
    /** Words that start a thing to do: what may follow the keyword without a pause, and starts a next step. */
    private const val VERBS = """open|launch|start|search|look|find|play|watch|tap|click|press|select|type|scroll|swipe|go|turn|switch|set|close|show|take|put|pull|bring|get|listen|pause|mute|enable|disable|increase|decrease|lower|raise|like|subscribe|share|call|message|text|send|dial|email|make|add|wake|remind|hit|choose"""
    /** Apps known by name: a search "on" one of these is an in-app search for sure. */
    private const val KNOWN_NAMES = """youtube|you tube|youtube music|yt music|google maps|maps|play store|google play|spotify|amazon|amazon prime|prime video|flipkart|myntra|meesho|swiggy|zomato|netflix|hotstar|jiohotstar|instagram|chrome|gmail|google photos|photos|gallery|settings|contacts|files|whatsapp|telegram|reddit|linkedin|pinterest|jiosaavn|gaana|wynk|apple music"""
    private val KNOWN = Regex("""^(?:$KNOWN_NAMES)$""", I)
    private val YOUTUBE = Regex("""^(youtube|you tube)$""", I)
    /** The web, which Sago searches itself: "search the web for…", "google it". */
    /** Google's own apps, which are not the web: "search Google Maps for petrol pumps". */
    private const val NOT_GOOGLE_APP = """(?! maps| play| photos| drive| keep| news| lens| docs| sheets| calendar| pay| fit| home)"""
    private const val WEB_WORDS = """(?:the )?(?:web|internet|net|google$NOT_GOOGLE_APP|online|bing|duck ?duck ?go)"""
    /** "Search is not working", "search engines other than Google": "search" the noun, not the verb. */
    private val NOT_SEARCH = Regex("""^(?:search|look)(?: up)?\s+(?:is|isn't|was|are|were|not|doesn't|don't|does|did|keeps|has|had|bar|box|engines?|history|results?|and|or|options?|buttons?|features?|functions?|algorithms?|terms?|console|optimi[sz]ation|operations?|trees?|space|query|queries|party|warrant)\b""", I)
    private val WEB_SEARCH = Regex("""^(?:$FIND|google)\b.*\b(?:on|in|using|with) $WEB_WORDS$|^(?:search|look) (?:on |in |up )?$WEB_WORDS\b|^google\b$NOT_GOOGLE_APP""", I)
    /** "Search for cats here", "search this app for cats": in the app on screen. */
    private const val HERE_WORDS = """here|in here|on here|right here|over here|in this app|on this app|in the app|on this page|in this page"""
    private val SEARCH_HERE = listOf(
        Regex("""^$FIND (.+?) (?:$HERE_WORDS)$""", I),
        Regex("""^(?:search|look) (?:here|in here|on here|over here|this app|in this app|on this app|this page|on this page|in the app)[,.]? (?:for )?(.+)$""", I),
    )
    /** "Open YouTube and search for cats", "open YouTube first, then look up headphones". */
    private val OPEN_SEARCH = Regex("""^(?:open|launch|start|go to|go on|switch to|fire up|bring up|pull up)(?: up)? (.+?)(?: app)?(?:[,.]?\s+(?:first|and|then|after that|also|now)\b[,.]?)*[,.]? $OPEN_FIND (?:for )?(.+)$""", I)
    /** "YouTube, search for cats". */
    private val APP_SEARCH = Regex("""^((?:the )?(?:$KNOWN_NAMES))(?: app)?[,.]? (?:and )?$FIND (?:for )?(.+)$""", I)
    /** "Search on YouTube, lofi songs". */
    private val SEARCH_APP_FIRST = Regex("""^$FIND (?:on|in) (?:the )?($KNOWN_NAMES)(?: app)?[,.]? (?:for )?(.+)$""", I)
    /** "Search YouTube for cats", "search in Spotify for jazz"; not "search for cats for my project". */
    private val SEARCH_APP_FOR = Regex("""^search (?:on |in |inside |through )?(?!for\b|about\b)(.+?)(?: app)? for (.+)$""", I)
    /** "On YouTube, search for cats". */
    private val ON_APP_SEARCH = Regex("""^(?:on|in|inside|within|over on) (.+?)(?: app)?[,.]? (?:and )?$FIND (?:for )?(.+)$""", I)
    /** "Search for Kotlin tutorials on YouTube in Hindi", "…on Google Maps near me": a known app, then more of the query. */
    private val SEARCH_ON_KNOWN = Regex("""^$FIND (?:for )?(.+?) (?:on|in|using|with) (?:the )?($KNOWN_NAMES)(?: app)?(?: (.+))?$""", I)
    /** "Search and play Kesariya on YouTube". */
    private val SEARCH_AND_PLAY = Regex("""^(?:search|look up|find)(?: for)? and play (.+?)(?: (?:on|in) (?:youtube|you tube))?$""", I)
    /** Not an app to search in: "find the error on this screen" is about the screen. */
    private val NOT_APP = Regex("""^(?:screen|this screen|page|this page|app|this app|phone|device|it|this|that|here|there)$""", I)
    /** "Search for restaurants in Chennai on Zomato": the app is after the last "on" or "in". */
    private val SEARCH_ON = Regex("""^($FIND) ((.+) (?:on|in|inside|using|with|from|through) (.+?))(?: app)?$""", I)
    /** "Search for cats": in the app on screen if it has a search (see [Command.SearchHere]). */
    private val SEARCH = Regex("""^search(?: up)?(?: for)? (.+)$""", I)
    /** After the keyword or another step, "find cats" and "look up cats" are searches too. */
    private val SEARCH_SURE = Regex("""^(?:search(?: up)?(?: for| about)?|look(?: up| for)|find(?! out\b)(?: me)?) (?:for )?(.+)$""", I)
    /** After the keyword or another step: "show me my subscriptions", "go to the Shorts tab" (see [Command.Show]). */
    private val SHOW = Regex("""^(?:show me|show|pull up|bring up|get me|take me to|go to|switch to) (?!how\b|what\b|why\b|where\b|when\b|the way\b)(.+)$""", I)
    /** A question, after the keyword: nothing for the phone to do. */
    private val ASKS = Regex("""^(?:what|what's|who|who's|whom|whose|why|how|how's|when|where|where's|which|is|are|was|were|do|does|did|should|shall|am)\b""", I)

    /** [text] is a question rather than something to do ("what is this"). */
    fun asks(text: String): Boolean = ASKS.containsMatchIn(core(text))
    /** "Play the second video": something on screen, by its place in the list. */
    private val PLAY_NTH = Regex("""^(?:play|watch|open|start) ((?:the )?(?:first|second|third|fourth|fifth|sixth|last|top|next|1st|2nd|3rd|4th|5th)(?: one| video| song| result| episode| track| clip| item| link| short)?)$""", I)
    private const val MEDIA_APPS = """youtube|you tube|youtube music|yt music|spotify|jiosaavn|gaana|wynk|apple music|amazon music|prime video|netflix|hotstar"""
    private val PLAY_IN = Regex("""^(?:play|watch|stream|listen to|put on) (.+?) (?:on|in|using|from) (?:the )?($MEDIA_APPS)(?: app)?$""", I)
    /** "On YouTube, play Kesariya". */
    private val PLAY_ON_APP = Regex("""^(?:on|in) (?:the )?($MEDIA_APPS)(?: app)?[,.]? (?:play|watch|put on|listen to) (.+)$""", I)
    /** The top result: after a YouTube search, played the way "play despacito" is. */
    private val TOP = Regex("""^(the )?(first|top|1st)( one| video| result| song)?$""", I)
    private val PLAY = Regex("""^(?:play|put on|listen to|watch) (?:me |us )?(.+)$""", I)
    /** "Play a game with me", "play along", "play chess with me": not something to look up. */
    private val NOT_PLAY = Regex("""^(a game|games|a quiz|trivia|with|along|around|20 questions|twenty questions|rock|dumb|hard to get|store|me|us|chess|ludo|cards|antakshari)\b|\bwith (me|us)$|\boffline$""", I)
    /** "Watch hours", "watch history": nouns, not "watch this". */
    private val NOT_WATCH = Regex("""^watch (out|hours?|time|history|later|list|party|face|my|your)\b""", I)
    /** "Play it", "play the video": the play button on screen, or the top result just searched for. */
    private val PLAY_IT = Regex("""^(it|this|that|it again|the video|this video|the song|this song|the track)$""", I)
    private val OPEN = Regex("""^(open|launch|start|run|load|fire up|bring up|switch to|go to)( up)? (the )?(.+?)( app| application)?$""", I)

    private const val SET = """(?:set|start|put|create|make|run|add)(?: me| up)?"""
    private val TIMER = listOf(
        Regex("""^$SET (?:a |an )?(?:timer|countdown)(?: for| of)? (.+)$""", I),
        Regex("""^$SET (?:a |an )?(.+?) (?:timer|countdown)$""", I),
        Regex("""^(?:timer|countdown) (?:for )?(.+)$""", I),
    )
    private val ALARM = listOf(
        Regex("""^(?:$SET (?:an? )?)?alarm (?:for|at) (.+)$""", I),
        Regex("""^$SET (?:an? )?(.+?) alarm$""", I),
    )
    private val WAKE_ME = Regex("""^wake me(?: up)? (?:at|by|around) (.+)$""", I)
    /** "Remind me to call mom at 5", "remind me at 5 to call mom", "set a reminder for 5 to call mom". */
    private val REMIND_AT = listOf(
        Regex("""^(?:remind me|set a reminder|make a reminder|create a reminder)(?: for| at)? (.+?) to (.+)$""", I) to (1 to 2),
        Regex("""^remind me to (.+) (?:at|by|around) (.+)$""", I) to (2 to 1),
    )
    /** "Remind me in 10 minutes to check the oven", "remind me to check the oven in 10 minutes". */
    private val REMIND_IN = listOf(
        Regex("""^(?:remind me|set a reminder) in (.+?) to (.+)$""", I) to (1 to 2),
        Regex("""^remind me to (.+) in (.+)$""", I) to (2 to 1),
    )
    private val CALL = Regex("""^(?:call|phone|ring|dial|video call|facetime) (?!it\b|me\b|numbers?\b)(.+)$|^(?:text|message|send a (?:message|text|whatsapp|email) to|send an email to|email|whatsapp) (.+)$""", I)
    /** "Call recording on OnePlus", "WhatsApp backup is stuck", "text to speech models": about calls and messages, not one to make. */
    private val NOT_CALL = Regex("""^(?:recordings?|logs?|history|quality|waiting|forwarding|settings?|heating|screen|to speech|backup|status|web|business|update|groups?|channels?)\b|\b(?:is|are|was|were|isn't|aren't|not|keeps?|stuck|working)\b""", I)
    /** "Turn on captions", "turn the lights off": a switch on screen if there is one by that name, else not Sago's to switch. */
    private val SWITCH_OTHER = listOf(
        Regex("""^(?:turn|switch) (on|off) ((?:the |my )?.+)$""", I) to (2 to 1),
        Regex("""^(?:turn|switch) ((?:the |my )?.+?) (on|off)$""", I) to (1 to 2),
    )
    private const val TORCH_WORDS = """(?:the |my )?(?:flash ?light|torch|flash)"""
    private val TORCH = listOf(
        Regex("""^(?:turn|switch|put|flip) (on|off) $TORCH_WORDS$""", I) to 1,
        Regex("""^(?:turn|switch|put|flip) $TORCH_WORDS (on|off)$""", I) to 1,
        Regex("""^$TORCH_WORDS (on|off)$""", I) to 1,
    )
    private val VOLUME_UP = Regex("""^(?:turn|crank|bring|put) (?:the |it |this )?(?:volume |sound |music )?up(?: the (?:volume|sound|music))?$|^(?:volume|sound) up$|^(?:increase|raise) (?:the )?(?:volume|sound)$|^(?:make it |turn it )?louder$""", I)
    private val VOLUME_DOWN = Regex("""^(?:turn|bring|put) (?:the |it |this )?(?:volume |sound |music )?down(?: the (?:volume|sound|music))?$|^(?:volume|sound) down$|^(?:decrease|lower|reduce) (?:the )?(?:volume|sound)$|^(?:make it |turn it )?(?:quieter|softer)$""", I)
    private val VOLUME_SET = Regex("""^(?:(?:set|turn|change|put) (?:the )?(?:volume|sound)(?: level)?|volume) (?:to |at )?(\d{1,3})(?: ?%| percent)?$""", I)
    private val VOLUME_MAX = Regex("""^(?:max|maximum|full) (?:volume|sound)$|^(?:turn|crank) (?:the )?volume (?:all the way )?up to (?:max|maximum|the max)$""", I)
    private const val RADIO_WORDS = """(?:the |my )?(wi-?fi|wi fi|bluetooth|blue tooth|airplane mode|aeroplane mode|flight mode)"""
    private val TOGGLE = listOf(
        Regex("""^(?:turn|switch|put) (on|off) $RADIO_WORDS$""", I) to (2 to 1),
        Regex("""^(?:turn|switch|put) $RADIO_WORDS (on|off)$""", I) to (1 to 2),
        Regex("""^$RADIO_WORDS (on|off)$""", I) to (1 to 2),
        Regex("""^(enable|disable|activate|deactivate) $RADIO_WORDS$""", I) to (2 to 1),
    )
    private val BATTERY = Regex(
        """^(?:how much battery(?: do i have| is left| have i got| left)?|(?:what(?:'s| is)|check|tell me) (?:my |the )?(?:phone'?s? )?battery(?: level| percentage| percent| status)?|how(?:'s| is) (?:my |the )?battery(?: doing)?|battery(?: level| percentage| status)?|how much charge(?: do i have| is left)?)$""",
        I,
    )

    /** The phone's own things: timers, alarms, the torch, volume, radios, battery. */
    private fun device(q: String): Command? {
        TIMER.firstNotNullOfOrNull { it.matchEntire(q) }?.let { m -> Spoken.duration(m.groupValues[1])?.let { return Command.Timer(it) } }
        REMIND_IN.firstNotNullOfOrNull { (r, g) -> r.matchEntire(q)?.let { m -> m.groupValues[g.first] to m.groupValues[g.second] } }?.let { (length, what) ->
            Spoken.duration(length)?.let { return Command.Timer(it, label = what.trim()) }
        }
        REMIND_AT.firstNotNullOfOrNull { (r, g) -> r.matchEntire(q)?.let { m -> m.groupValues[g.first] to m.groupValues[g.second] } }?.let { (at, what) ->
            Spoken.time(at)?.let { return Command.Alarm(it, morning = "morning" in at.lowercase(), label = what.trim()) }
        }
        WAKE_ME.matchEntire(q)?.let { m -> Spoken.time(m.groupValues[1])?.let { return Command.Alarm(it, morning = true) } }
        ALARM.firstNotNullOfOrNull { it.matchEntire(q) }?.let { m ->
            val said = m.groupValues[1]
            Spoken.time(said)?.let { return Command.Alarm(it, morning = "morning" in said.lowercase()) }
        }
        TORCH.firstNotNullOfOrNull { (r, g) -> r.matchEntire(q)?.groupValues?.get(g) }?.let { return Command.Torch(it.equals("on", true)) }
        when {
            VOLUME_UP.matches(q) -> return Command.Volume(up = true)
            VOLUME_DOWN.matches(q) -> return Command.Volume(up = false)
            VOLUME_MAX.matches(q) -> return Command.Volume(percent = 100)
        }
        VOLUME_SET.matchEntire(q)?.let { m -> m.groupValues[1].toInt().takeIf { it <= 100 }?.let { return Command.Volume(percent = it) } }
        TOGGLE.firstNotNullOfOrNull { (r, g) -> r.matchEntire(q)?.let { m -> m.groupValues[g.first] to m.groupValues[g.second] } }?.let { (radio, state) ->
            val r = when {
                radio.lowercase().startsWith("blue") -> Radio.BLUETOOTH
                radio.lowercase().startsWith("w") -> Radio.WIFI
                else -> Radio.AIRPLANE
            }
            return Command.Toggle(r, state.lowercase() in setOf("on", "enable", "activate"))
        }
        if (BATTERY.matches(q)) return Command.Battery
        return null
    }

    /** Said with the [KEYWORD]: a thing to do on the phone, never a question for the model. */
    fun keyworded(question: String): Boolean = KEYWORD_LEAD.containsMatchIn(core(question))

    /** The question with its "hey Sago, can you" and "for me, please" taken off. */
    fun core(question: String): String {
        var s = question.replace('’', '\'').replace(FILLER, "").replace(PAUSE_AFTER_FOR, "$1 ").replace(STUTTER, "$1")
        for ((spoken, name) in SPOKEN_NAMES) s = s.replace(spoken, name)
        return s.replace(LEAD, "").replace(TAIL, "").trim()
    }

    /** "Start command mode", "control mode". */
    private val CONTROL_ON = Regex("""^(?:(?:start|enter|turn on|open|go into|go to|switch to|begin)\s+(?:the )?)?(?:command|control) mode(?: on)?$""", I)
    private val CONTROL_OFF = Regex("""^(?:(?:exit|stop|leave|end|close|quit|turn off|cancel|get out of)\s+(?:the )?(?:command|control) mode|(?:command|control) mode off)$""", I)
    /** In command mode, ways to say it's over. */
    private val DONE = Regex("""^(?:exit|quit|done|i'm done|i am done|we're done|all done|that's all|that's it|that'll be all|stop|stop it|stop listening|enough|thanks|thank you|bye|goodbye|cancel|never ?mind)$""", I)

    /**
     * What to do, or null for a question. [sure]: a thing to do for certain (the model's rewrite of a
     * keyword request), so a bare "find cats" is a search too. [commandMode]: said in command mode, so
     * taken as if said with the keyword; a question there is still answered.
     */
    fun parse(question: String, sure: Boolean = false, commandMode: Boolean = false): Command? {
        val tidy = question.replace('’', '\'').replace(FILLER, "")
        val said = core(question)
        val keyword = KEYWORD_LEAD.find(said)
        val asCommand = keyword != null || commandMode
        if (!asCommand && QUESTION_TAIL.containsMatchIn(tidy)) return null
        val q = if (keyword != null) core(said.substring(keyword.range.last + 1)) else said
        // The keyword alone turns command mode on, and said again in it, off.
        if (q.isEmpty()) return if (keyword != null) Command.Control(on = !commandMode) else null
        if (CONTROL_ON.matches(q)) return Command.Control(true)
        if (CONTROL_OFF.matches(q) || (commandMode && DONE.matches(q))) return Command.Control(false)
        if (commandMode && keyword == null && (ASKS.containsMatchIn(q) || QUESTION_TAIL.containsMatchIn(tidy))) return null
        if (q.split(' ').size > MAX_WORDS) return if (asCommand) Command.Unclear(q) else null
        val firm = sure || asCommand
        val steps = steps(q, sure = firm || CONTINUES.containsMatchIn(tidy), firm = firm) ?: return if (asCommand) Command.Unclear(q) else null
        // After the keyword, a sentence the rules couldn't split is the model's to read ("open YouTube and
        // like the first video" would otherwise look for an app called "YouTube and like the first video").
        if (asCommand && steps.size == 1 && runsOn(steps[0])) return Command.Unclear(q)
        return merged(steps, firm = firm)
    }

    /** Where one step ends and the next begins: "open YouTube, then search…", "…and play the first one". */
    private val SEPARATOR = Regex("""\s*(?:[,;]|\.(?=\s))\s*(?:and\s+)?(?:then\s+)?(?:after that,?\s+)?|\s+(?:and then|and also|and after that,?|after that,?|and|then)\s+""", I)
    /** Words that start a next step: an argument holding ", then play…" ran on past its own step. */
    private val NEXT_STEP = Regex("""(?:[,;.]|\b(?:and|then))\s+(?:(?:then|also|now|after that,?)\s+)*(?:$VERBS)\b""", I)
    /** The verb of "turn on Bluetooth and Wi-Fi", "hit like and subscribe": said once for both. */
    private val SHARED_VERB = Regex("""^(?:(?:turn|switch) (?:on|off)|(?:tap|click|press|hit|select)(?: on)?|enable|disable)\b""", I)
    private const val MAX_STEPS = 4
    /** One command is short; longer is a question, or several commands. A search or typing may be longer. */
    private const val MAX_STEP_WORDS = 14
    private const val MAX_LONG_STEP_WORDS = 24
    private val LONG_STEP = Regex("""^(?:search|type|look up|look for)\b""", I)
    private const val MAX_WORDS = 40
    private val AND = Regex("""\band\b""", I)

    /**
     * [q] as one command, or as several in a row when it runs on ("open YouTube and then search for
     * lofi" opened YouTube alone on the phone). A split counts only when every part is a command, so
     * "search for tom and jerry" stays one search.
     */
    private fun steps(q: String, sure: Boolean, firm: Boolean, depth: Int = 0): List<Command>? {
        val whole = one(q, sure, firm)
        if (whole != null && !runsOn(whole)) return listOf(whole)
        if (depth < MAX_STEPS - 1) for (m in SEPARATOR.findAll(q)) {
            val left = core(q.substring(0, m.range.first))
            val right = core(q.substring(m.range.last + 1))
            if (left.isEmpty() || right.isEmpty()) continue
            // The first part stands on its own ("find the derivative of x squared and then show me the steps"
            // is a question); the parts after it carry on from it, so a bare "find cats" there is a search.
            val first = one(left, sure, firm)?.takeIf { !runsOn(it) } ?: continue
            val rest = steps(right, sure = true, firm = true, depth = depth + 1)
                ?: SHARED_VERB.find(left)?.takeIf { first is Command.Tap || first is Command.Toggle || first is Command.Torch || first is Command.Switch }
                    ?.let { verb -> steps("${verb.value} $right", sure = true, firm = true, depth = depth + 1) }
                ?: continue
            return listOf(first) + rest
        }
        return whole?.let { listOf(it) }
    }

    /** An argument that holds the next step ("YouTube and then search for lofi"). */
    private fun runsOn(c: Command): Boolean = when (c) {
        is Command.Open -> NEXT_STEP.containsMatchIn(c.name)
        is Command.SearchIn -> NEXT_STEP.containsMatchIn(c.app) || NEXT_STEP.containsMatchIn(c.query)
        is Command.SearchHere -> NEXT_STEP.containsMatchIn(c.query)
        is Command.Play -> NEXT_STEP.containsMatchIn(c.what)
        is Command.Tap -> NEXT_STEP.containsMatchIn(c.target)
        // "Turn on Bluetooth and Wi-Fi": two switches.
        is Command.Switch -> NEXT_STEP.containsMatchIn(c.what) || AND.containsMatchIn(c.what)
        is Command.Show -> NEXT_STEP.containsMatchIn(c.what)
        else -> false
    }

    /**
     * Steps that are one thing: "open YouTube" then "search for cats" is a search in YouTube; "open
     * YouTube" then "play X" plays X there. [firm]: said after the keyword, so an app named is an app.
     */
    private fun merged(steps: List<Command>, firm: Boolean): Command {
        val out = ArrayList<Command>()
        for (s in steps) {
            val joined = when (val prev = out.lastOrNull()) {
                is Command.Open -> when {
                    s is Command.SearchHere -> Command.SearchIn(prev.name, s.query)
                    s is Command.Play && YOUTUBE.matches(prev.name) -> s
                    s is Command.Play -> Command.SearchIn(prev.name, s.what)
                    else -> null
                }
                // YouTube's top result ("…and play the first one", "…and play it"), played the way "play despacito"
                // is: once the results are in.
                is Command.SearchIn ->
                    if (s is Command.Tap && s.play && (TOP.matches(s.target) || s.target == PLAY_BUTTON) && YOUTUBE.matches(prev.app)) Command.Play(prev.query) else null
                else -> null
            }
            if (joined != null) out[out.lastIndex] = joined else out += s
        }
        val all = if (!firm) out else out.map {
            when (it) {
                is Command.Open -> it.copy(strict = true)
                // No app by that name: the whole thing searched in the app on screen ([Command.SearchIn.otherwise]).
                is Command.SearchIn -> if (it.otherwise == null) it.copy(sure = true) else it
                else -> it
            }
        }
        return all.singleOrNull() ?: Command.Steps(all)
    }

    /**
     * One command, or null. [sure]: a bare "find cats" is a search too (see [Command.SearchHere]).
     * [firm]: said after the keyword or another step, so "show me X" and "go to X" are things to do.
     */
    private fun one(q: String, sure: Boolean, firm: Boolean): Command? {
        if (q.isEmpty() || q.split(' ').size > (if (LONG_STEP.containsMatchIn(q)) MAX_LONG_STEP_WORDS else MAX_STEP_WORDS)) return null
        if (NOT_OPEN.containsMatchIn(q)) return null
        when {
            BACK.matches(q) -> return Command.Nav(NavAction.BACK)
            HOME.matches(q) -> return Command.Nav(NavAction.HOME)
            RECENTS.matches(q) -> return Command.Nav(NavAction.RECENTS)
            NOTIFICATIONS.matches(q) -> return Command.Nav(NavAction.NOTIFICATIONS)
            QUICK.matches(q) -> return Command.Nav(NavAction.QUICK_SETTINGS)
            SCREENSHOT.matches(q) -> return Command.Nav(NavAction.SCREENSHOT)
            LOCK.matches(q) -> return Command.Nav(NavAction.LOCK)
        }
        device(q)?.let { return it }
        CALL.matchEntire(q)?.let { m ->
            val call = m.groupValues[1].isNotEmpty()
            if (!NOT_CALL.containsMatchIn(if (call) m.groupValues[1] else m.groupValues[2])) return Command.Cannot(if (call) "make calls" else "send messages")
        }
        SWITCH_OTHER.firstNotNullOfOrNull { (r, g) -> r.matchEntire(q)?.let { m -> m.groupValues[g.first] to m.groupValues[g.second] } }?.let { (what, state) ->
            if (what.lowercase() !in setOf("it", "this", "that")) return Command.Switch(what.trim(), state.equals("on", ignoreCase = true))
        }
        SCROLL.matchEntire(q)?.let { m ->
            return Command.Scroll(Direction.valueOf(m.groupValues[3].uppercase()))
        }
        if (SEARCH_BAR.matches(q)) return Command.Tap("the search bar")
        TAP.matchEntire(q)?.let { m ->
            val target = m.groupValues[3].trim()
            // "Press release" is a phrase, not a button.
            if (target.isNotEmpty() && !NOT_TAP.containsMatchIn(target) && (target.split(' ').size <= MAX_TAP_WORDS || PLACE.containsMatchIn(target))) return Command.Tap(target)
        }
        PLAY_NTH.matchEntire(q)?.let { m -> return Command.Tap(m.groupValues[1], play = true) }
        // "Play despacito on YouTube" plays it, as "play despacito" does; other apps get the search.
        fun playIn(what: String, app: String): Command = if (YOUTUBE.matches(app)) Command.Play(what) else Command.SearchIn(app, what)
        if (!NOT_WATCH.containsMatchIn(q)) {
            PLAY_IN.matchEntire(q)?.let { m -> return playIn(m.groupValues[1].trim(), m.groupValues[2].trim()) }
            PLAY.matchEntire(q)?.let { m ->
                val what = m.groupValues[1].trim()
                if (PLAY_IT.matches(what)) return Command.Tap(PLAY_BUTTON, play = true)
                if (what.isNotEmpty() && !NOT_PLAY.containsMatchIn(what)) return Command.Play(what)
            }
        }
        PLAY_ON_APP.matchEntire(q)?.let { m -> return playIn(m.groupValues[2].trim(), m.groupValues[1].trim()) }
        SEARCH_AND_PLAY.matchEntire(q)?.let { m -> return Command.Play(m.groupValues[1].trim()) }
        if (!NOT_TYPING.containsMatchIn(q)) TYPE.matchEntire(q)?.let { m ->
            return Command.Type(m.groupValues[1].trim(), m.groupValues[2].trim().ifEmpty { null }, submit = m.groupValues[3].isNotEmpty())
        }
        // "Search the web for…" is Sago's own search: a question.
        if (WEB_SEARCH.containsMatchIn(q)) return null
        if (!NOT_SEARCH.containsMatchIn(q)) {
            search(q, sure)?.let { return it }
            SEARCH.matchEntire(q)?.let { m -> return Command.SearchHere(m.groupValues[1].trim(), sure) }
            if (sure) SEARCH_SURE.matchEntire(q)?.let { m -> return Command.SearchHere(m.groupValues[1].trim(), sure = true) }
        }
        if (firm) SHOW.matchEntire(q)?.let { m -> return Command.Show(m.groupValues[1].trim()) }
        OPEN.matchEntire(q)?.let { m ->
            val verb = m.groupValues[1].lowercase()
            val name = m.groupValues[4].trim()
            // "Start a timer", "open a new tab": not app names.
            if (name.isEmpty() || Regex("""^(a|an|my|some)\s""", I).containsMatchIn(name)) return null
            // "Open Sesame is from which story?": a question with "open" in it.
            if (QUESTION_WORD.containsMatchIn(name)) return null
            // An app's name is a word or two: a long one is more likely something said than an app.
            return Command.Open(name, strict = (verb == "open" || verb == "launch") && name.split(' ').size <= MAX_APP_WORDS)
        }
        return null
    }

    /** "Open source software", "open-ended questions", "launch date of…": "open" and "launch" as nouns and adjectives. */
    private val NOT_OPEN = Regex("""^open[- ](?:source|sourced|ended|minded|world|access|mic|house|heart|air|sesame|book exam|secret|question|letter|season|plan office)\b|^launch (?:date|dates|event|price|time|timing|year)\b""", I)
    /** "Play it": the play button on screen ([Command.Tap] with play), or after a search the top result. */
    const val PLAY_BUTTON = "play"
    private val QUESTION_WORD = Regex("""\b(which|what|who|whom|whose|why|how|when|where|is|are|was|were)\b""", I)
    private const val MAX_APP_WORDS = 4

    /** A search in an app the user named, or in the one on screen ("here"); null when [q] is neither. */
    private fun search(q: String, sure: Boolean): Command? {
        SEARCH_HERE.firstNotNullOfOrNull { it.matchEntire(q) }?.let { return Command.SearchHere(it.groupValues[1].trim(), sure = true) }
        OPEN_SEARCH.matchEntire(q)?.let { m -> return Command.SearchIn(appName(m.groupValues[1]), m.groupValues[2].trim()) }
        APP_SEARCH.matchEntire(q)?.let { m -> return Command.SearchIn(appName(m.groupValues[1]), m.groupValues[2].trim()) }
        SEARCH_APP_FIRST.matchEntire(q)?.let { m -> return Command.SearchIn(appName(m.groupValues[1]), m.groupValues[2].trim()) }
        SEARCH_APP_FOR.matchEntire(q)?.let { m -> inApp(m.groupValues[1], m.groupValues[2], otherwise = Command.SearchHere(q.substringAfter(' '), sure))?.let { return it } }
        ON_APP_SEARCH.matchEntire(q)?.let { m -> inApp(m.groupValues[1], m.groupValues[2], otherwise = null)?.let { return it } }
        SEARCH_ON_KNOWN.matchEntire(q)?.let { m ->
            return Command.SearchIn(appName(m.groupValues[2]), listOf(m.groupValues[1], m.groupValues[3]).filter { it.isNotBlank() }.joinToString(" ").trim())
        }
        SEARCH_ON.matchEntire(q)?.let { m ->
            // "Search for flights in May", with no app called May, is "search for flights in May" in the app on
            // screen, as a bare "search for…" is; "find hotels in Paris" is a question, unless said as a command.
            val verb = m.groupValues[1].lowercase()
            val all = Command.SearchHere(m.groupValues[2].removePrefix("for ").trim(), sure)
            val searching = verb.startsWith("search") || (sure && (verb.startsWith("find") || verb.startsWith("look")))
            inApp(m.groupValues[4], m.groupValues[3], otherwise = all.takeIf { searching })?.let { return it }
        }
        return null
    }

    /**
     * A search for [query] in [app]: for sure when it is an app known by name, else only if the phone has
     * one by that name, and [otherwise] if it hasn't.
     */
    private fun inApp(app: String, query: String, otherwise: Command?): Command? {
        val name = appName(app)
        if (name.isEmpty() || name.split(' ').size > 3 || NOT_APP.matches(name)) return null
        return if (KNOWN.matches(name)) Command.SearchIn(name, query.trim()) else Command.SearchIn(name, query.trim(), sure = false, otherwise = otherwise)
    }

    private val ARTICLE = Regex("""^(the|my)\s+""", I)

    private fun appName(said: String): String = said.trim().trimEnd(',', '.').replace(ARTICLE, "").trim()

    /** Says "screen" outright. */
    private val SAYS_SCREEN = Regex("""\b(my|this|the) (screen|display|phone screen)\b|\bon (the )?screen\b""", I)
    /** Asks what is being looked at, without saying where: "what am I looking at", "what do you see", "what's this". */
    private val LOOKS = Regex("""\bwhat (am i|i['’]?m|i am) (looking at|seeing)\b|\bwhat do you see\b|\bwhat can you see\b|\bwhat('s| is) (this|that)\s*[?.]*$""", I)
    /** Says "screen" outright, or can only mean it. */
    private val NAMES_SCREEN = Regex(
        """\b(my|this|the) (screen|display|phone screen)\b|\bon (the )?screen\b|\bwhat (am i|i['’]?m|i am) (looking at|seeing|reading)\b|\bwhat do you see\b|\bwhat can you see\b""",
        I,
    )
    /**
     * The world through the camera, not the screen: "what's in front of me", "what am I holding",
     * "describe my surroundings", "read this label". Saying "screen" always means the screen.
     */
    private val NAMES_SURROUNDINGS = Regex(
        """\b(in front of me|around me|my surroundings|the surroundings|where i am|this room|this place|through the camera|with the camera|using the camera|use the camera|with your camera|camera view|on the camera|in the camera|what (am i|i['’]?m|i am) holding|in my hands?|look around|take a look around|point(ing)? (the|my) (phone|camera))\b""" +
            """|\b(read|what does) (this|the|that) (label|sign|letter|paper|document|menu|packet|package|bottle|box|board|note|poster|book|page of the book|card|ticket|receipt|bill|screen of the tv|tv)\b""" +
            """|\bwhat('s| is) (this|that) (thing|object|item|bottle|box|packet|medicine|plant|food|dish|animal|bird|device|gadget)\b""" +
            """|\blook at (this|that) (thing|object|item|bottle|box|packet|label|medicine|plant|food|dish|animal|device)\b""",
        I,
    )

    /** "What's in front of me?": a question for the camera. Never one that names the screen. */
    fun aboutSurroundings(question: String): Boolean =
        NAMES_SURROUNDINGS.containsMatchIn(question) && !SAYS_SCREEN.containsMatchIn(question) && !SCREEN_WORDS.containsMatchIn(question)

    /**
     * "What am I looking at?", "what do you see?", "what's this?" with nothing to say where: the world,
     * when the RealSense camera is plugged in (the user wears or holds it to see for them); else the screen.
     */
    fun looksAround(question: String): Boolean =
        LOOKS.containsMatchIn(question) && !SAYS_SCREEN.containsMatchIn(question) && !SCREEN_WORDS.containsMatchIn(question)

    private val SCREEN_WORDS = Regex("""\b(screen|app|page|website|tab|notification|message|email|chat)\b""", I)
    /** Points at something without saying where: the screen if Sago can see it, else an ordinary question. */
    private val POINTS = Regex(
        """\b(this|the current) (app|page|message|error|notification|email|post|article|chat)\b|\bread (this|it|that) (out|to me)\b|\bwhat does (this|it) say\b|\bwhat does this mean\b|\bwhat('s| is) (this|that)\s*[?.]*$""",
        I,
    )

    /** The question is about what is on the screen, so it needs a look at it. */
    fun aboutScreen(question: String): Boolean = NAMES_SCREEN.containsMatchIn(question) || POINTS.containsMatchIn(question)

    /** The question can only be about the screen: with no way to see it, say so rather than guess. */
    fun namesScreen(question: String): Boolean = NAMES_SCREEN.containsMatchIn(question)
}

/** How well a spoken name fits a label on screen or an app's name, 0 to 100. Tolerant of speech-to-text spellings. */
object Match {
    /** Words that say what kind of thing it is, not which one. */
    private val NOISE = setOf("the", "a", "an", "my", "on", "button", "link", "icon", "tab", "option", "item", "app", "application", "one")

    fun norm(s: String): String = s.lowercase().replace(NON_WORD, "")

    fun words(s: String): List<String> = s.lowercase().split(NON_WORD).filter { it.isNotBlank() }

    fun score(query: String, label: String): Int {
        val qw = words(query).filter { it !in NOISE }.ifEmpty { words(query) }
        val lw = words(label)
        val q = qw.joinToString("")
        val l = lw.joinToString("")
        if (q.isEmpty() || l.isEmpty()) return 0
        if (q == l) return 100
        // "Subscribe" in "Subscribe to Veritasium": every spoken word is there, as a word.
        if (qw.all { it in lw }) return 92 - min(22, (lw.size - qw.size) * 3)
        // "WhatsApp" heard as "what's app", "YouTube" as "you tube".
        if (q.length >= 4 && l.startsWith(q)) return 85
        if (l.length >= 4 && q.startsWith(l)) return 78
        val d = levenshtein(q, l)
        if (q.length >= 4 && d <= max(1, q.length / 6)) return 82
        val hits = qw.count { w -> lw.any { it == w || (w.length >= 4 && it.length >= 4 && levenshtein(w, it) <= 1) } }
        return if (hits == 0) 0 else 30 + 40 * hits / qw.size
    }

    /** The best-scoring item at or above [threshold]; ties go to the shorter label (the more specific one). */
    fun <T> best(query: String, items: List<T>, threshold: Int = 75, label: (T) -> String): T? =
        items.map { it to score(query, label(it)) }
            .filter { it.second >= threshold }
            .maxWithOrNull(compareBy<Pair<T, Int>> { it.second }.thenByDescending { label(it.first).length })
            ?.first

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")
}
