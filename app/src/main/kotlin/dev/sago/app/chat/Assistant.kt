package dev.sago.app.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import dev.sago.app.data.Conversation
import dev.sago.app.data.ConversationStore
import dev.sago.app.data.Speaker
import dev.sago.app.data.Turn
import dev.sago.app.data.TurnDetails
import dev.sago.app.data.TurnStatus
import dev.sago.app.engine.EngineHost
import dev.sago.app.engine.EngineState
import dev.sago.core.llm.ChatSpec
import dev.sago.core.llm.HistoryMessage
import dev.sago.core.llm.LlmChat
import dev.sago.core.llm.Part
import dev.sago.core.llm.ToolSpec
import dev.sago.app.net.FreshnessRouter
import dev.sago.app.net.Route
import dev.sago.app.net.SearchService
import dev.sago.app.voice.ControlMode
import dev.sago.realsense.RealSense
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * What the user is looking at when they asked: from the assist overlay, or read by screen control.
 * Stays on the phone. [asked]: the question is about the screen (not just asked over it).
 */
/** [pkg]: the app on screen, when known: where "search for cats" searches. */
class ScreenContext(val screenshot: Bitmap?, val text: String?, val asked: Boolean = false, val pkg: String? = null)

/** What Sago is doing right now. The voice states (listening, speaking) arrive in Milestone 3. */
enum class Activity { IDLE, THINKING }

/**
 * Runs one turn at a time: records the user's turn, streams Sago's reply into the store, and keeps
 * one model conversation per stored conversation so the KV cache carries over between turns.
 */
class Assistant(
    private val context: Context,
    private val engine: EngineHost,
    private val store: ConversationStore,
    private val search: SearchService,
    private val scope: CoroutineScope,
    /** The RealSense depth camera, for "what's in front of me". */
    private val realSense: RealSense,
) {
    private val _activity = MutableStateFlow(Activity.IDLE)
    val activity: StateFlow<Activity> = _activity.asStateFlow()

    // Touched only on the engine thread.
    private var chat: LlmChat? = null
    private var chatFor: String? = null
    private var chatGeneration = -1
    /** Whether the model conversation offers web_search: only when a search key is set. */
    private var chatSearch = false
    private var chatCreatedAt = 0L

    @Volatile private var stopRequested = false
    /** Set by [interrupt]: how much of the reply was spoken before the user cut in. */
    @Volatile private var interruptedAt: Int? = null

    /** The reply being taken back by [retract], with the question it answered. */
    @Volatile private var retracting: Pair<String, String>? = null
    /** Question turn id per reply turn id, for [retract]. */
    private val questionOf = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Told to the model with the next question after the user cut off a reply it had finished writing. */
    @Volatile private var cutNote: String? = null

    /** Voice timings for replies whose details aren't written yet. Guarded by itself. */
    private val notes = HashMap<String, (TurnDetails) -> TurnDetails>()

    /** Callbacks for a spoken turn: the voice loop speaks the reply as it streams. */
    class Hooks(
        val onReplyCreated: (replyId: String) -> Unit = {},
        val onDelta: (String) -> Unit = {},
        /** Something short to say while Sago searches ("Checking the web."), not part of the reply. */
        val onFiller: (String) -> Unit = {},
        /** The reply is complete (or failed or stopped); [ok] is false when nothing should be spoken. */
        val onComplete: (ok: Boolean) -> Unit = {},
    )

    private val debuggable = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0

    /** Opening apps, and tapping, scrolling and typing on the screen. */
    val actions = Actions(context, dev.sago.app.device.Apps(context), ::pickElement, ::rewriteCommand) { assistScreen?.pkg }

    /** The assist overlay's capture of the app it opened over, while it shows; for questions about the screen. */
    @Volatile var assistScreen: ScreenContext? = null

    /** The latest camera picture, what the depth camera measured in it, and when: for "tell me more" about it. */
    private class Look(val at: Long, val file: File, val measured: String?)
    @Volatile private var lastLook: Look? = null

    /**
     * What the depth camera measured, said by Sago itself and not by the model: given the distances on a
     * 3x3 grid, the model put the wall's (1.4 m) on the monitor in front of it (0.7 m), and for someone who
     * can't see, a wrong distance is worse than none. Straight ahead is the nearest real surface in the
     * middle of the picture (its 10th percentile): the typical distance there said "about 3 metres" for the
     * wall behind a person 0.6 m from the camera. A side is named when something there, at the camera's
     * height, is much closer. The bottom row is left out: from a camera at chest height it is the floor.
     * Null when nothing was measured.
     */
    private fun measured(still: RealSense.Still): String? {
        val ahead = still.nearest[4]
        val said = mutableListOf<String>()
        // Darkness is measured too: asked to judge it, the model called a clear picture (86 of 255) too dark.
        if (brightness(still.picture) < DARK_LUMA) said += DARK_NOTICE
        if (ahead > 0f) said += "The nearest thing straight ahead is ${spokenDistance(ahead)} away."
        listOf("on your left" to still.nearest[3], "on your right" to still.nearest[5])
            .filter { (_, d) -> d > 0f && d < CLOSE_SIDE_M && (ahead <= 0f || d < ahead * CLOSER_BY) }
            .minByOrNull { it.second }
            ?.let { (side, d) -> said += "Something $side is closer, ${spokenDistance(d)} away." }
        return said.joinToString(" ").ifEmpty { null }
    }

    /** The picture's mean brightness, 0-255, from an 80x60 sample of its pixels. */
    private fun brightness(picture: Bitmap): Int {
        var sum = 0L
        var n = 0
        for (y in 0 until 60) for (x in 0 until 80) {
            val p = picture.getPixel(x * picture.width / 80, y * picture.height / 60)
            sum += (299 * ((p shr 16) and 0xFF) + 587 * ((p shr 8) and 0xFF) + 114 * (p and 0xFF)) / 1000
            n++
        }
        return (sum / n).toInt()
    }

    /** "about 70 centimetres", "about 1.4 metres", "about 1 metre", "about 4 metres". */
    private fun spokenDistance(m: Float): String = when {
        m < 0.95f -> "about ${(kotlin.math.round(m * 10).toInt() * 10).coerceAtLeast(10)} centimetres"
        m < 3f -> "%.1f".format(java.util.Locale.ROOT, m).removeSuffix(".0").let { if (it == "1") "about 1 metre" else "about $it metres" }
        else -> "about ${kotlin.math.round(m).toInt()} metres"
    }

    /** The camera permission isn't granted: Sago's own screen asks for it, the one place Android allows that. */
    private fun askForCamera() {
        actions.stepAside()
        runCatching {
            context.startActivity(
                android.content.Intent(context, dev.sago.app.MainActivity::class.java)
                    .putExtra(dev.sago.app.MainActivity.EXTRA_ASK_CAMERA, true)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { Log.w(TAG, "Could not open Sago to ask for the camera", it) }
    }

    /** The latest search's results and when, for "tell me more" a little later. */
    @Volatile private var lastSearch: Pair<Long, List<dev.sago.app.net.SearchResult>>? = null
    /** Pages of the latest search already read: "tell me more" goes on to the next one. */
    private val readUrls = java.util.Collections.synchronizedSet(HashSet<String>())

    /** The first readable page among the top results (videos and social posts skipped), with the result it came from. */
    private suspend fun readTop(results: List<dev.sago.app.net.SearchResult>): Pair<dev.sago.app.net.SearchResult, dev.sago.app.net.Page>? {
        for (r in results.filter { it.url != null && it.url !in readUrls && UNREADABLE.none { host -> it.site.endsWith(host) } }.take(2)) {
            search.read(r.url!!)?.let { readUrls += r.url; return r to it }
        }
        return null
    }

    /** The turn in flight. A new turn waits for it, e.g. after a barge-in cancelled it. */
    private var job: Job? = null

    fun send(text: String, image: Uri? = null, hooks: Hooks? = null, screen: ScreenContext? = null) {
        if (text.isBlank() && image == null) {
            hooks?.onComplete?.invoke(false)
            return
        }
        val previous = job
        _activity.value = Activity.THINKING
        job = scope.launch {
            previous?.join()
            _activity.value = Activity.THINKING
            stopRequested = false
            interruptedAt = null
            val reply = Turn(speaker = Speaker.SAGO, text = "", status = TurnStatus.STREAMING)
            // Development builds: the reply exactly as streamed, to check against what is stored and spoken.
            val pieces = StringBuilder()
            var ok = false
            try {
                val commandMode = ControlMode.active.value
                val command = if (image == null) dev.sago.app.device.Commands.parse(text, commandMode = commandMode) else null
                // "Command, search for lofi songs": the keyword starts command mode, so what comes next needs no "Hey Sago".
                if (!commandMode && command != null && command !is dev.sago.app.device.Command.Control &&
                    dev.sago.app.device.Commands.keyworded(text) && dev.sago.app.device.ScreenControl.on
                ) {
                    ControlMode.enter()
                    actions.stepAside()
                }
                // "What's in front of me?": a picture from the RealSense camera, its distance measured, described for
                // someone who can't see it. A bare "what am I looking at" too while the camera is plugged in.
                // "Tell me more" a little after: the same picture again, for what wasn't said yet.
                val looking = command == null && image == null && screen == null &&
                    (dev.sago.app.device.Commands.aboutSurroundings(text) || (realSense.plugged && dev.sago.app.device.Commands.looksAround(text)))
                val earlierLook = lastLook?.takeIf { System.currentTimeMillis() - it.at < LOOK_FOLLOW_UP_MS }
                val lookAgain = !looking && command == null && image == null && screen == null && earlierLook != null &&
                    FOLLOW_UP.containsMatchIn(text) && text.trim().split(' ').size <= FOLLOW_UP_WORDS
                if (!looking && !lookAgain) lastLook = null
                var cameraProblem: String? = null
                val photo = when {
                    looking -> {
                        // Said at once: the user holds still while the picture is taken.
                        if (realSense.plugged) hooks?.onFiller?.invoke(LOOKING)
                        when (val shot = realSense.still()) {
                            is RealSense.Shot.Taken -> saveImage(shot.still.picture).also {
                                lastLook = Look(System.currentTimeMillis(), it, measured(shot.still))
                                shot.still.picture.recycle()
                                // "Tell me more" is about this picture now, not an earlier web search.
                                lastSearch = null
                            }
                            RealSense.Shot.Absent -> {
                                cameraProblem = "The RealSense camera isn't plugged in. Connect it to the phone and ask me again."
                                null
                            }
                            RealSense.Shot.NeedsCameraPermission -> {
                                askForCamera()
                                cameraProblem = "I need the camera permission for the RealSense. I've opened Sago so you can allow it; then ask me again."
                                null
                            }
                            RealSense.Shot.NeedsUsbPermission -> {
                                cameraProblem = "Allow Sago to use the RealSense camera in the message on the screen, then ask me again."
                                null
                            }
                            is RealSense.Shot.Failed -> {
                                Log.w(TAG, "RealSense: ${shot.why}")
                                cameraProblem = "I couldn't use the RealSense camera just now: ${shot.why}."
                                null
                            }
                        }
                    }
                    lookAgain -> earlierLook.file
                    else -> null
                }
                // "What's on my screen?": look at it now, through screen control or the overlay's capture.
                val screen = screen ?: if (!looking && !lookAgain && command == null && image == null && dev.sago.app.device.Commands.aboutScreen(text)) lookAtScreen() else null
                val imageFile = image?.let { importImage(it) } ?: photo ?: screen?.screenshot?.let { saveImage(it) }
                val screenText = screen?.text?.takeIf { it.isNotBlank() }
                val prior = store.current.value
                val asked = Turn(speaker = Speaker.USER, text = text.trim(), imagePath = imageFile?.absolutePath, screenText = screenText)
                questionOf[reply.id] = asked.id
                store.addTurn(asked)
                store.addTurn(reply)
                hooks?.onReplyCreated?.invoke(reply.id)
                // Things to do rather than questions ("open YouTube", "tap Subscribe"): no model needed,
                // except to pick among things on screen, so this comes before waiting for one.
                val done = cameraProblem ?: command?.let { actions.run(it, text.trim()) }
                    // Said with the keyword: a thing to do on the phone, never one for the model to answer.
                    ?: (if (dev.sago.app.device.Commands.keyworded(text)) "I couldn't do that on the phone." else null)
                    ?: if (image == null && screen == null) Clock.answer(text) ?: Capabilities.answer(text, dev.sago.app.device.ScreenControl.on) else null
                if (done != null) {
                    store.updateTurn(reply.id) { it.copy(text = done) }
                    hooks?.onDelta?.invoke(done)
                    store.updateTurn(reply.id, persist = true) { it.copy(status = TurnStatus.DONE) }
                    ok = true
                    return@launch
                }
                // A model still loading (first start, or a swap): wait for it rather than drop the question.
                awaitModel()
                // Not when the camera took the question: "what am I looking at" names the screen too.
                if (screen == null && image == null && photo == null && dev.sago.app.device.Commands.namesScreen(text)) {
                    val say = "I can't see your screen from here. Turn on screen control in my settings, or long-press the power button over the app and ask again."
                    store.updateTurn(reply.id, persist = true) { it.copy(text = say, status = TurnStatus.DONE) }
                    hooks?.onDelta?.invoke(say)
                    ok = true
                    return@launch
                }
                val model = (engine.state.value as? EngineState.Ready)?.model ?: error("The model isn't ready yet")
                // Taken back already (the user went on mid-sentence): no search, no model.
                if (stopRequested) throw IllegalStateException("retracted")
                val question = text.trim()
                // "What's hundred dollars in rupees" has no word the router looks for, and the model
                // answered from memory (8,085 against the day's 9,528): a question a free source knows is looked up.
                val route = FreshnessRouter.route(question, hasScreen = screenText != null || imageFile != null)
                    .let { if (it == Route.AMBIGUOUS && search.configured && search.hasFactSource(question)) Route.FORCE else it }
                val recency = FreshnessRouter.recency(question)
                var searches = 0
                var offline = false
                var filled = false
                fun filler() {
                    // Only when there is a search to wait for: with no key set it said "Checking the web."
                    // and then that it couldn't.
                    if (!filled && search.configured) hooks?.onFiller?.invoke(CHECKING)
                    filled = true
                }

                // Facts that change: search first, so the model answers from fresh results. With no
                // search set up the model isn't told about searching at all: told it "could not search",
                // E2B and E4B answered "Who's the Chief Minister of Tamil Nadu?" with a refusal.
                var preface: String? = null
                // This turn's latest search results, which read_page refers to by number.
                var results: List<dev.sago.app.net.SearchResult> = emptyList()
                if (route == Route.FORCE && !search.configured) offline = true
                // "Tell me more" shortly after a search: read the top page of that search. The model never
                // called read_page on its own on the phone; snippets always looked enough to it.
                val wantsDetail = DETAIL.containsMatchIn(question)
                val earlier = lastSearch?.takeIf { System.currentTimeMillis() - it.first < FOLLOW_UP_MS }?.second
                if (route != Route.FORCE && earlier != null && FOLLOW_UP.containsMatchIn(question) && question.split(' ').size <= FOLLOW_UP_WORDS) {
                    filler()
                    results = earlier
                    preface = readTop(earlier)?.let { (r, page) ->
                        searches++
                        "The page of result [${earlier.indexOf(r) + 1}] (${r.site}: ${page.title}), read just now:\n${page.text}\n\n" +
                            "Answer from this page in up to five spoken sentences and name the source."
                    }
                }
                if (route == Route.FORCE && search.configured) {
                    filler()
                    preface = when (val o = search.search(FreshnessRouter.query(question), recency, question)) {
                        is SearchService.Outcome.Found -> {
                            searches++
                            results = o.results
                            lastSearch = System.currentTimeMillis() to o.results
                            readUrls.clear()
                            if (debuggable) Log.i(TAG, "Search results given: ${SearchService.format(o.results).replace('\n', ' ')}")
                            // Asked for details: read the top result's page now rather than hope the model asks.
                            val page = if (wantsDetail) readTop(o.results)?.also { searches++ } else null
                            "Web search results from just now (${o.provider}):\n${SearchService.format(o.results)}\n\n" +
                                (page?.let { (r, p) -> "The page of result [${o.results.indexOf(r) + 1}] (${p.title}), read just now:\n${p.text}\n\n" }.orEmpty()) +
                                (if (page != null) "Answer from these in up to five spoken sentences and name the source."
                                else "Answer from these results in at most two spoken sentences and name the source.") +
                                (if (page == null && o.results.any { it.url != null }) " If they don't hold the answer, call read_page with the number of the most promising result." else "")
                        }
                        is SearchService.Outcome.Unavailable -> {
                            offline = true
                            // "Say it may be out of date" alone got refusals on the phone ("I do not have
                            // up-to-date information about the Chief Minister of Tamil Nadu").
                            "You could not search the web just now (${o.reason}). Give your best answer from memory anyway " +
                                "(as of ${Prompts.KNOWLEDGE_CUTOFF}), then add in a few words that it may have changed. Don't refuse."
                        }
                    }
                }
                val parts = buildList {
                    // Screenshots come with their text, so the image can be cheap (70 tokens matched 280 in the
                    // M1 bench at a third of the latency). A photo, or a screen that exposes little text (Chrome's
                    // feed gave 103 characters of button labels on the phone), has only the image to go on.
                    val textCarries = (screenText?.length ?: 0) >= RICH_SCREEN_TEXT_CHARS
                    // A photo of the world has no text to lean on: the most the model can take in. The RealSense's
                    // 640x480 picture goes in whole: adding its two halves as close-ups (which helped the phone's
                    // 1920x1440 photos) showed a person in the middle three times, and the model saw two people.
                    imageFile?.let { add(Part.ImageFile(it, visualBudget = if (textCarries && photo == null) 70 else 280)) }
                    val body = when {
                        looking -> "$LOOK_PROMPT\nQuestion: $question"
                        lookAgain -> "$LOOK_MORE_PROMPT\nQuestion: $question"
                        // Up to four sentences got a 25-second list of every app on the home screen.
                        screenText != null && screen?.asked == true ->
                            "The user is asking about what is on their phone's screen (screenshot attached). What is on it, top to bottom:\n$screenText\n\n$SCREEN_PROMPT\nQuestion: $question"
                        screenText != null ->
                            "The user opened you over this screen (screenshot attached). Use it only if the question is about it.\n" +
                                "Text on the screen:\n$screenText\n\nQuestion: $question"
                        else -> question
                    }
                    val clock = Clock.preface(question)
                    val full = listOfNotNull(cutNote.also { cutNote = null }, preface, clock, body.ifEmpty { null }).joinToString("\n\n")
                    if (full.isNotEmpty()) add(Part.Text(full))
                }
                val onText: (String) -> Unit = { delta ->
                    if (debuggable) synchronized(pieces) { pieces.append(delta).append('|') }
                    store.updateTurn(reply.id) { it.copy(text = (it.text + delta).trimStart()) }
                    hooks?.onDelta?.invoke(delta)
                }
                if (stopRequested) throw IllegalStateException("retracted")
                // The measured distance first: it is ready now, and the model's description takes a few seconds.
                if (looking) lastLook?.measured?.let { onText("$it ") }
                val first = engine.run { e ->
                    chatFor(e, prior, need = estimate(parts) + MAX_OUTPUT_TOKENS)
                        .also { c -> if (debuggable) Log.i(TAG, "Turn starts at ${tokensIn(c)} tokens of context, needs about ${estimate(parts) + MAX_OUTPUT_TOKENS}") }
                        .send(parts, onText)
                }
                var result = first
                // The model asked to search or to read a result's page: do it and hand the outcome back, at most three times.
                var rounds = 0
                while (rounds < 3 && interruptedAt == null && !stopRequested) {
                    val call = result.toolCalls.firstOrNull { it.name == WEB_SEARCH.name || it.name == READ_PAGE.name } ?: break
                    rounds++
                    filler()
                    if (call.name == READ_PAGE.name) {
                        val n = call.arguments["result"]?.toString()?.toDoubleOrNull()?.toInt()
                        val target = n?.let { results.getOrNull(it - 1) }
                        val page = target?.url?.let { search.read(it) }
                        if (page != null) searches++
                        // As much of the page as the conversation has room for (see SAFE_CONTEXT_TOKENS).
                        val fits = (engine.run { roomLeft() } - TOOL_OVERHEAD_TOKENS) * CHARS_PER_TOKEN
                        val response = when {
                            target == null -> mapOf("error" to "There is no result number $n. Answer from the results you have.")
                            page == null -> mapOf("error" to "That page could not be read. Answer from the snippets you have.")
                            fits < MIN_PAGE_CHARS -> mapOf("error" to "There is no room left to read the page. Answer from the snippets you have.")
                            else -> mapOf("source" to target.site, "title" to page.title, "text" to page.text.take(fits))
                        }
                        result = engine.run { checkNotNull(chat).sendToolResults(listOf(READ_PAGE.name to gson.toJson(response)), onText) }
                        continue
                    }
                    val q = FreshnessRouter.query(call.arguments["query"]?.toString().orEmpty().ifBlank { question })
                    val response = when (val o = search.search(q, recency)) {
                        is SearchService.Outcome.Found -> {
                            searches++
                            results = o.results
                            lastSearch = System.currentTimeMillis() to o.results
                            readUrls.clear()
                            val fits = (engine.run { roomLeft() } - TOOL_OVERHEAD_TOKENS) * CHARS_PER_TOKEN
                            mapOf("results" to SearchService.format(o.results).take(fits.coerceAtLeast(MIN_PAGE_CHARS)), "source" to o.provider)
                        }
                        is SearchService.Outcome.Unavailable -> {
                            offline = true
                            mapOf(
                                "error" to "Search unavailable: ${o.reason}",
                                "instruction" to "Give your best answer from memory anyway (as of ${Prompts.KNOWLEDGE_CUTOFF}), then add in a few words that it may have changed. Don't refuse.",
                            )
                        }
                    }
                    result = engine.run { checkNotNull(chat).sendToolResults(listOf(WEB_SEARCH.name to gson.toJson(response)), onText) }
                }
                val cut = interruptedAt
                // After a stop the runtime's conversation state is uncertain; rebuild it from history next turn.
                if (stopRequested || cut != null) engine.run { dropChat() }
                val s = result.stats
                val note = synchronized(notes) { notes.remove(reply.id) } ?: { d -> d }
                store.updateTurn(reply.id, persist = true) {
                    it.copy(
                        text = it.text.trim().ifEmpty { result.text.trim() },
                        status = when {
                            cut != null -> TurnStatus.INTERRUPTED
                            stopRequested -> TurnStatus.STOPPED
                            else -> TurnStatus.DONE
                        },
                        spokenChars = cut,
                        details = note(
                            TurnDetails(
                                model, first.stats.wallTtftMs, s.wallFirstSentenceMs, s.wallTotalMs, s.decodeTokPerSec, first.stats.prefillTokens,
                                usedInternet = searches > 0, searches = searches, offline = offline && searches == 0,
                            ),
                        ),
                    )
                }
                ok = !stopRequested && cut == null
            } catch (t: Throwable) {
                val cut = interruptedAt
                if (stopRequested || cut != null) {
                    store.updateTurn(reply.id, persist = true) {
                        it.copy(status = if (cut != null) TurnStatus.INTERRUPTED else TurnStatus.STOPPED, spokenChars = cut)
                    }
                } else {
                    Log.e(TAG, "Turn failed", t)
                    // The model conversation may be in a bad state; start a fresh one next time.
                    engine.runCatching { run { dropChat() } }
                    store.updateTurn(reply.id, persist = true) { it.copy(status = TurnStatus.FAILED, error = t.message ?: t::class.simpleName) }
                }
            } finally {
                if (debuggable) {
                    Log.i(TAG, "Reply pieces: ${synchronized(pieces) { pieces.toString() }}")
                    Log.i(TAG, "Reply stored: ${store.current.value.turns.find { it.id == reply.id }?.text}")
                }
                synchronized(notes) { notes.remove(reply.id) }
                if (retracting?.first == reply.id) forget(reply.id)
                questionOf.remove(reply.id)
                _activity.value = Activity.IDLE
                // After a stop, cut or retract the model conversation is rebuilt from history. Start now,
                // while the user is still talking: on the phone a retracted "Who's the…" made the whole
                // question wait 2.6 s for its first word.
                prepare()
                hooks?.onComplete?.invoke(ok)
            }
        }
    }

    /** Stops the reply being written. The text so far is kept. */
    fun stop() {
        if (_activity.value == Activity.IDLE) return
        stopRequested = true
        chat?.cancel()
    }

    /**
     * The user spoke over the reply [replyId] after [spokenChars] characters had been heard. Stops
     * the reply if it is still being written and marks it at the cut.
     */
    fun interrupt(replyId: String, spokenChars: Int) {
        if (_activity.value != Activity.IDLE) {
            interruptedAt = spokenChars
            chat?.cancel()
        } else {
            var heard: String? = null
            store.updateTurn(replyId, persist = true) {
                if (it.status != TurnStatus.DONE) return@updateTurn it
                heard = it.text.take(spokenChars)
                it.copy(status = TurnStatus.INTERRUPTED, spokenChars = spokenChars)
            }
            // The model has the whole reply in its context. Rebuilding it from history so it only "said" what
            // was spoken cost seconds on a long conversation; telling it where it was cut costs a few tokens.
            heard?.let { cutNote = "(The user cut you off. They heard only: \"${it.trim()}\")" }
        }
    }

    /**
     * The user hadn't finished: they paused, Sago began answering, and they went on before it said a
     * word. Takes back that reply and its question; the voice loop asks the whole question again.
     */
    fun retract(replyId: String) {
        val question = questionOf[replyId] ?: return
        retracting = replyId to question
        if (_activity.value != Activity.IDLE) {
            stopRequested = true
            chat?.cancel()
        } else {
            scope.launch { forget(replyId); prepare() }
        }
    }

    /** Drops a retracted question and reply from the conversation and from the model's context. */
    private suspend fun forget(replyId: String) {
        val (_, question) = retracting?.takeIf { it.first == replyId } ?: return
        retracting = null
        store.removeTurns(setOf(question, replyId))
        runCatching { engine.run { dropChat() } }
    }

    /** The screen right now: screen control's reading of it, with the overlay's screenshot when there is one. */
    private suspend fun lookAtScreen(): ScreenContext? {
        val overlay = assistScreen
        val read = withContext(Dispatchers.Default) { dev.sago.app.device.ScreenControl.read(context.packageName) }
        val t0 = System.nanoTime()
        val result = when {
            read != null -> ScreenContext(
                overlay?.screenshot ?: dev.sago.app.device.ScreenControl.screenshot(read.windowId),
                "App: ${read.app}\n${read.outline()}", asked = true,
            )
            overlay != null -> ScreenContext(overlay.screenshot, overlay.text, asked = true)
            else -> null
        }
        Log.i(TAG, "Screen: ${read?.let { "${it.app}, ${it.elements.size} elements" } ?: if (overlay != null) "the overlay's capture" else "none"}, " +
            "screenshot ${result?.screenshot?.let { "${it.width}x${it.height}" } ?: "none"} (%.0f ms)".format((System.nanoTime() - t0) / 1e6))
        return result
    }

    /** Development builds: which element the model picks for [said] on a screen listed in [outline]. */
    fun debugPick(said: String, outline: String) {
        scope.launch {
            val t0 = System.nanoTime()
            val n = pickElement(said, outline)
            Log.i(TAG, "Pick test: \"$said\" -> $n: ${outline.lines().firstOrNull { it.startsWith("$n. ") }} (%.0f ms)".format((System.nanoTime() - t0) / 1e6))
            prepare()
        }
    }

    /** Which numbered element of [outline] the user meant: one short greedy answer from a throwaway conversation. */
    private suspend fun pickElement(said: String, outline: String): Int? {
        awaitModel()
        if (engine.state.value !is EngineState.Ready) return null
        val answer = runCatching {
            engine.run { e ->
                dropChat()
                e.newChat(ChatSpec(systemPrompt = PICK_PROMPT, maxOutputTokens = 8)).use { c ->
                    c.send(listOf(Part.Text("On the screen:\n$outline\n\nThe user said: \"$said\"\nWhich number?"))).text
                }
            }
        }.onFailure { Log.w(TAG, "Could not pick an element", it) }.getOrNull()
        Log.i(TAG, "Picked for \"$said\": $answer")
        return answer?.let { Regex("""\d+""").find(it)?.value?.toIntOrNull() }?.takeIf { it > 0 }
    }

    /**
     * A request said with the keyword that no rule knows ("like this video"), put as plain commands the
     * rules do know ("tap like"), one a line: a short greedy answer from a throwaway conversation.
     */
    private suspend fun rewriteCommand(said: String, screen: String?): String? {
        awaitModel()
        if (engine.state.value !is EngineState.Ready) return null
        val t0 = System.nanoTime()
        val answer = runCatching {
            engine.run { e ->
                dropChat()
                e.newChat(ChatSpec(systemPrompt = REWRITE_PROMPT, maxOutputTokens = REWRITE_MAX_TOKENS)).use { c ->
                    c.send(listOf(Part.Text(screen?.let { "On the screen now:\n$it\n\n" }.orEmpty() + "Request: $said"))).text
                }
            }
        }.onFailure { Log.w(TAG, "Could not rewrite a request as commands", it) }.getOrNull()
        Log.i(TAG, "Rewrote \"$said\" as \"${answer?.replace('\n', '|')}\" (%.0f ms)".format((System.nanoTime() - t0) / 1e6))
        return answer
    }

    /**
     * Development builds: [prompt] in a fresh, greedy conversation (no history), logging the text
     * exactly as streamed, piece by piece, and joined. For checking what the model writes against
     * what reaches the screen and the voice.
     */
    fun probe(prompt: String, withHistory: Boolean = false, withTools: Boolean = false, sampled: Boolean = false, turns: Int = 1, historyMax: Int = Int.MAX_VALUE) {
        scope.launch {
            runCatching {
                engine.run { e ->
                    dropChat()
                    val pieces = ArrayList<String>()
                    // With the open conversation's history prefilled, as a real turn has it.
                    val history = if (withHistory) historyOf(store.current.value).takeLast(historyMax) else emptyList()
                    e.newChat(ChatSpec(systemPrompt = Prompts.system(canSearch = withTools), maxOutputTokens = 160, history = history, prefillOnCreate = withHistory, tools = if (withTools) listOf(WEB_SEARCH, READ_PAGE) else emptyList(), temperature = if (sampled) 0.7 else 0.0, topK = if (sampled) 40 else 1)).use { c ->
                        // Several turns in one conversation, as a real chat runs: the later ones are the test.
                        repeat(turns) { n ->
                            pieces.clear()
                            val r = c.send(listOf(Part.Text(prompt))) { pieces += it }
                            Log.i(TAG, "Probe (MTP ${if (engine.speculative) "on" else "off"}, history ${history.size} messages, tools $withTools, sampled $sampled, turn ${n + 1}/$turns, ${runCatching { c.tokenCount() }.getOrDefault(-1)} tokens, ${pieces.size} pieces): \"${r.text}\"")
                        }
                        Log.i(TAG, "Probe pieces: ${pieces.joinToString("|")}")
                    }
                }
            }.onFailure { Log.e(TAG, "Probe failed", it) }
            prepare()
        }
    }

    /** Adds voice timings to a reply, now or, if it is still being written, when it finishes. */
    fun annotate(replyId: String, change: (TurnDetails) -> TurnDetails) {
        synchronized(notes) {
            if (store.current.value.turns.find { it.id == replyId }?.details == null) {
                val earlier = notes[replyId]
                notes[replyId] = if (earlier == null) change else { d -> change(earlier(d)) }
                return
            }
        }
        store.updateTurn(replyId, persist = true) { t -> t.details?.let { t.copy(details = change(it)) } ?: t }
    }

    /** Forgets the model-side conversation, e.g. after the user switches or clears conversations. */
    fun reset() {
        scope.launch {
            runCatching { engine.run { dropChat() } }
            prepare()
        }
    }

    /**
     * Builds the model conversation for the open conversation ahead of time, prefilling the system
     * prompt, tools and history, so the user's next question only pays for its own words. On the
     * OnePlus 15 that is the difference between ~1.4 s and ~0.3 s to the first token.
     */
    fun prepare() {
        if (engine.state.value !is EngineState.Ready || _activity.value != Activity.IDLE) return
        scope.launch {
            runCatching { engine.run { e -> chatFor(e, store.current.value) } }
                .onFailure { Log.w(TAG, "Could not prepare the conversation", it) }
        }
    }

    /**
     * Returns the model conversation for [prior] with room for [need] more tokens (the turn's question,
     * whatever comes with it, and the answer) under [SAFE_CONTEXT_TOKENS], restoring as much of its
     * text history as fits when it has to start a new one. Engine thread only.
     */
    private fun chatFor(e: dev.sago.core.llm.LlmEngine, prior: Conversation, need: Int = TYPICAL_TURN_TOKENS): LlmChat {
        val current = chat
        // The system prompt carries the date and time, so an old conversation is rebuilt (from history).
        val fresh = System.currentTimeMillis() - chatCreatedAt < CHAT_MAX_AGE_MS
        val reusable = current != null && fresh && chatFor == prior.id && chatGeneration == engine.generation && chatSearch == search.configured &&
            tokensIn(current) + need <= SAFE_CONTEXT_TOKENS
        if (reusable) return current!!
        dropChat()
        var history = minOf(HISTORY_TOKENS, SAFE_CONTEXT_TOKENS - BASE_TOKENS - need)
        while (true) {
            val created = e.newChat(
                ChatSpec(
                    systemPrompt = Prompts.system(canSearch = search.configured),
                    temperature = 0.7,
                    topK = 40,
                    maxOutputTokens = MAX_OUTPUT_TOKENS,
                    tools = if (search.configured) listOf(WEB_SEARCH, READ_PAGE) else emptyList(),
                    history = historyOf(prior, history),
                    prefillOnCreate = true,
                ),
            )
            val over = tokensIn(created) + need - SAFE_CONTEXT_TOKENS
            // The estimate of the history was short: once more with less (or none).
            if (over > 0 && history > 0) {
                Log.i(TAG, "New conversation $over tokens over the budget; keeping less history")
                created.close()
                history = if (history > over + 100) history - over - 100 else 0
                continue
            }
            chat = created
            chatFor = prior.id
            chatGeneration = engine.generation
            chatSearch = search.configured
            chatCreatedAt = System.currentTimeMillis()
            return created
        }
    }

    /**
     * Waits out a model load or swap. A swap passes through Unloaded on its way to Loading: a question
     * that came in at that moment on the phone failed with "The model isn't ready yet".
     */
    private suspend fun awaitModel() {
        fun busy(s: EngineState) = s is EngineState.Loading || s is EngineState.Unloaded
        // Unloaded for memory, say: a question is reason enough to load it again.
        if (engine.state.value is EngineState.Unloaded) engine.ensureLoaded()
        if (busy(engine.state.value)) withTimeoutOrNull(LOAD_WAIT_MS) { engine.state.first { !busy(it) } }
    }

    private fun tokensIn(c: LlmChat): Int = runCatching { c.tokenCount() }.getOrDefault(SAFE_CONTEXT_TOKENS)

    /** Tokens the open conversation can still take in, keeping room for the answer. Engine thread only. */
    private fun roomLeft(): Int = chat?.let { SAFE_CONTEXT_TOKENS - MAX_OUTPUT_TOKENS - tokensIn(it) } ?: 0

    /** Roughly what [parts] take in the context: about 3.5 characters a token, generously, plus each image's budget. */
    private fun estimate(parts: List<Part>): Int = parts.sumOf { p ->
        when (p) {
            is Part.Text -> (p.text.length / 3.5).toInt() + 12
            is Part.ImageFile -> (p.visualBudget ?: 280) + 16
            is Part.AudioFile -> 300
        }
    }

    private fun dropChat() {
        runCatching { chat?.close() }
        chat = null
        chatFor = null
    }

    /** The most recent finished turns that fit in [maxTokens], as text (images become a note). */
    private fun historyOf(c: Conversation, maxTokens: Int = HISTORY_TOKENS): List<HistoryMessage> {
        val usable = c.turns.filter { it.status != TurnStatus.FAILED && (it.text.isNotBlank() || it.imagePath != null) }
        val picked = ArrayDeque<HistoryMessage>()
        var tokens = 0
        for (t in usable.asReversed()) {
            val text = buildString {
                if (t.screenText != null) append("[The user asked about their screen.] ")
                else if (t.imagePath != null) append("[The user shared an image here.] ")
                val spoken = t.spokenChars
                if (t.status == TurnStatus.INTERRUPTED && spoken != null) append(t.text.take(spoken)).append(" [interrupted]")
                else append(t.text)
            }.let { if (t.speaker == Speaker.SAGO) forHistory(it) else it }
            // About 4 characters a token, and each message's turn markers cost a few more.
            val cost = text.length / 4 + MESSAGE_TOKENS
            if (tokens + cost > maxTokens) break
            tokens += cost
            picked.addFirst(HistoryMessage(fromUser = t.speaker == Speaker.USER, text = text))
        }
        // Gemma's template expects the history to start with a user turn.
        while (picked.isNotEmpty() && !picked.first().fromUser) picked.removeFirst()
        return picked.toList()
    }

    /** Copies the image into app storage, scaled so its long edge is at most 1024 px. */
    private suspend fun importImage(uri: Uri): File = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "images").apply { mkdirs() }
        val out = File(dir, "${UUID.randomUUID()}.jpg")
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val scale = minOf(1f, MAX_IMAGE_EDGE.toFloat() / maxOf(w, h))
            decoder.setTargetSize(maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
        out
    }

    /** Saves a screenshot the same way: JPEG, long edge at most 1024 px. */
    private suspend fun saveImage(src: Bitmap): File = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "images").apply { mkdirs() }
        val out = File(dir, "${UUID.randomUUID()}.jpg")
        val scale = minOf(1f, MAX_IMAGE_EDGE.toFloat() / maxOf(src.width, src.height))
        val scaled = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true) else src
        FileOutputStream(out).use { scaled.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        if (scaled !== src) scaled.recycle()
        out
    }

    private companion object {
        const val TAG = "Sago"
        const val CHECKING = "Checking the web."
        const val LOOKING = "Taking a look."
        /** "Tell me more" this soon after a camera picture is about that picture. */
        const val LOOK_FOLLOW_UP_MS = 5 * 60 * 1000L
        /** A side is named when something there is this close, and this much closer than straight ahead. */
        const val CLOSE_SIDE_M = 1.5f
        const val CLOSER_BY = 0.6f
        /** Below this mean brightness (of 255) the picture is too dark to see much; the phone camera face down measured 37. */
        const val DARK_LUMA = 45
        const val DARK_NOTICE = "It's very dark here, so I can only see a little."
        /**
         * What Sago said itself in a camera reply (the measured distances, the darkness notice), and the
         * model's own remarks on the picture's quality: left out of the history the model reads back, or it
         * starts every later description the same way ("The image is dark and blurry" for a clear picture).
         */
        val SAID_BY_SAGO = Regex(
            """The nearest thing straight ahead is about .*? away\.\s*|Something on your (left|right) is closer, about .*? away\.\s*|""" +
                Regex.escape(DARK_NOTICE) + """\s*""",
        )
        val PICTURE_REMARKS = Regex(
            """^(I cannot make out[^.]*\.|(The|This) (image|picture) is (somewhat |quite |very )?(dark|blurry|blurred)[^.]*\.|Try (moving|adjusting)[^.]*\.)\s*""",
        )

        /** A camera reply as the model reads it back in its history. */
        fun forHistory(reply: String): String {
            var text = reply.replace(SAID_BY_SAGO, "").trim()
            while (true) text = PICTURE_REMARKS.find(text)?.let { text.substring(it.range.last + 1) } ?: break
            return text.trim()
        }
        /**
         * For someone who can't see the scene: what is there, with colour, material and place, not a category
         * ("a workplace environment" was the user's example of what not to say). Shaped by Be My Eyes, Seeing AI
         * and the DIAGRAM and Cooper Hewitt guidelines: problems with the picture first, then hazards, then the
         * place, then things nearest first. No example objects: small models copy them into the answer.
         */
        const val LOOK_PROMPT = "You are describing what the camera of a blind person sees, spoken aloud to them, in five or six plain sentences. " +
            "No lists, and never start with \"this image shows\". Never mention the picture itself, its light or its sharpness; if you can't make something out, just say you can't tell what it is. " +
            "Then one sentence on where this is and the main thing in view. Then name the important things one by one, nearest first, " +
            "each with its colour, material, size and state, and where it is: left, middle or right, near or far, or on, beside or behind something else. " +
            "Don't give distances in metres or centimetres: they have just heard the ones a depth camera measured. " +
            "Name the things themselves, never just the kind of place. Describe people only by their clothes and what they are doing, never their skin, body, age or looks. " +
            "Read large text exactly. When you name something that could trip or hurt them, such as a step, a wet floor, glass, something hot or a moving vehicle, warn them. " +
            "Say only what you clearly see; if you can't tell, say so. Never say a path is clear or safe. " +
            "If they asked about something specific, answer that first."
        const val LOOK_MORE_PROMPT = "The same picture again; the person is blind and wants more detail. Don't repeat what you already said. " +
            "In about five plain spoken sentences with no lists, add the next layer: the other things with their colour, material, size and position; " +
            "the background and surfaces such as the floor, walls and table; any text you can read clearly, quoted exactly, and which text is too small or blurred to read; " +
            "then the light and anything at the edges. Use the same words for position as before. If a detail is uncertain, say it looks like, or that you can't tell."
        /** Up to four sentences got a 25-second list of every app on the home screen; groups keep it short and concrete. */
        const val SCREEN_PROMPT = "Describe it so someone who can't see it could picture it, in three to five short spoken sentences: " +
            "first which app or screen it is, then the main content in concrete terms (a video's title and channel, a message's sender and what it says, " +
            "a product's name and price, and short values such as the time or the temperature), then the main things to tap. Group alike things rather than listing them (\"a grid of app icons, including YouTube and WhatsApp\"), " +
            "and don't read out the list numbers."
        const val CHAT_MAX_AGE_MS = 60 * 60 * 1000L
        /** Below this much screen text, the screenshot carries the content and gets the full image budget. */
        const val RICH_SCREEN_TEXT_CHARS = 300
        /**
         * E4B loads in about 7-14 s on the phone, but a switch from E2B right after an update took 36 s, and a
         * question asked meanwhile failed at 30 s with "The model isn't ready yet".
         */
        const val LOAD_WAIT_MS = 60_000L

        /** Asking for more than a headline: read the top page, not just the snippets. */
        val DETAIL = Regex("""\b(details?|detailed|in depth|tell me more|more about|more on (that|this|it)|explain|elaborate|summari[sz]e|full story|the article|read (it|that|the page))\b""", RegexOption.IGNORE_CASE)
        /** A follow-up with no new topic ("tell me more", "explain that"); "explain photosynthesis" is not one. */
        val FOLLOW_UP = Regex(
            """^\s*(ok(ay)?,?\s+|so,?\s+|and\s+)?(please\s+)?(tell me more|more details?|give me (more |the )?details|any more details|explain (that|this|it)|elaborate|go on|what else|read (it|that|the article|the page))\b""",
            RegexOption.IGNORE_CASE,
        )
        /** "Tell me more" this soon after a search, and this short, means the same topic. */
        const val FOLLOW_UP_MS = 10 * 60 * 1000L
        const val FOLLOW_UP_WORDS = 8
        /** Pages without readable text: videos and social posts. */
        val UNREADABLE = listOf("youtube.com", "youtu.be", "instagram.com", "facebook.com", "x.com", "twitter.com", "tiktok.com")
        val gson = com.google.gson.Gson()
        const val PICK_PROMPT = "You match what the user said to one element on their phone's screen. The elements are listed top to bottom, " +
            "some with the app's name for them in brackets. \"The second video\" means the second element that is a video, counting only those. " +
            "Reply with that element's number only, or 0 if none fits."
        /** Only forms the rules in Commands read; "none" when the phone can't do it. */
        const val REWRITE_PROMPT = "You turn a request to a phone assistant into commands it can carry out on the phone. " +
            "Reply with the commands only, one per line, each in one of these forms:\n" +
            "open <app>\nsearch <app> for <words>\nsearch here for <words>\nplay <song or video>\ntap <name of something on the screen>\n" +
            "type <text>\nscroll down\nscroll up\ngo back\ngo home\n" +
            "Use the names the screen shows for things to tap. A question is not a request: reply none. If none of these can do it, reply: none\n\n" +
            "Request: like this video\ntap like\n\nRequest: find a chill playlist on Spotify and play it\nsearch spotify for chill playlist\ntap the first result\n\n" +
            // On the phone "what is this" came back as "search here for what is this".
            "Request: what is this\nnone\n\nRequest: call my brother\nnone"
        const val REWRITE_MAX_TOKENS = 48

        /** One argument only: small models pass single-argument calls far more reliably (research §7). */
        /** One argument, a number from the result list: easier for a small model than a URL. */
        val READ_PAGE = ToolSpec(
            name = "read_page",
            description = "Read the full text of one of your search results when its snippet doesn't answer the question.",
            params = listOf(ToolSpec.Param("result", "integer", "The result's number from the list, like 1")),
        )

        val WEB_SEARCH = ToolSpec(
            name = "web_search",
            description = "Search the web for facts that change: news, prices, scores, weather, current officeholders, " +
                "recent releases, opening hours. Use it whenever the answer may have changed since your knowledge cutoff.",
            params = listOf(ToolSpec.Param("query", "string", "A short web search query, under 12 words")),
        )
        /** A spoken answer of up to five sentences is about 150 tokens. */
        const val MAX_OUTPUT_TOKENS = 256
        const val MAX_IMAGE_EDGE = 1024
        /**
         * The whole conversation, answer included, stays under this. Past 2,048 tokens E4B on the GPU
         * drops digits and words: "15% of 240 is 0" at 2,042 tokens and "1113.1" at 2,149 in a live chat;
         * on padded prompts, right at 1,779 tokens and wrong from 2,058 on, with MTP on or off (LiteRT-LM
         * 0.18.0, maxNumTokens 4096). Earlier "Android 17" -> "Android 7" was the same thing.
         */
        const val SAFE_CONTEXT_TOKENS = 1990
        /** The longest history a new conversation starts with: a few exchanges. */
        const val HISTORY_TOKENS = 700
        /** System prompt and tools, about 500 tokens on the phone, before any history. */
        const val BASE_TOKENS = 520
        /** Room kept free between turns, for a typical next question and its answer. */
        const val TYPICAL_TURN_TOKENS = 400
        /** Gemma's turn markers around each history message. */
        const val MESSAGE_TOKENS = 6
        /** A tool result's wrapping (name, JSON keys, source, title). */
        const val TOOL_OVERHEAD_TOKENS = 60
        /** Conservative for web text, so what is cut to fit does fit. */
        const val CHARS_PER_TOKEN = 3
        const val MIN_PAGE_CHARS = 300
    }
}
