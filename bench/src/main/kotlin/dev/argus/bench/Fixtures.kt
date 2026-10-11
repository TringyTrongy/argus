package dev.argus.bench

import dev.argus.core.llm.ToolSpec

/** Fixed benchmark inputs. Everything here is synthetic: no personal data. */
object Fixtures {

    // ---- T1: screenshot questions -------------------------------------------------------------

    data class Question(val text: String, val expectAny: List<String>)

    data class Screen(
        val id: String,
        /** What an AssistStructure text dump of this screen would roughly contain. */
        val screenText: String,
        val questions: List<Question>,
    )

    val screens = listOf(
        Screen(
            id = "settings",
            screenText = """
                Internet
                Airplane mode: Off
                Wi-Fi: On
                Connected: Harbor-5G (Excellent signal)
                Saved networks: Cafe_Guest, Linksys-82
                Mobile data: Jio 5G, 3.4 GB used this month
                Battery: 62%, about 9 h left
            """.trimIndent(),
            questions = listOf(
                Question("Which Wi-Fi network am I connected to?", listOf("harbor")),
                Question("Is airplane mode on?", listOf("off", "not on", "isn't on", "not enabled", "disabled")),
                Question("How much mobile data have I used this month?", listOf("3.4")),
            ),
        ),
        Screen(
            id = "chat",
            screenText = """
                Priya
                Priya: Dinner at 7:30 at Saravana Bhavan, Mylapore?
                Priya: Please bring the concert tickets
                You: Sure, see you there
                Priya: Table is booked for 4 people
            """.trimIndent(),
            questions = listOf(
                Question("What time is dinner?", listOf("7:30", "7.30", "seven thirty")),
                Question("What should I bring?", listOf("ticket", "tickets")),
                Question("How many people is the table for?", listOf("4", "four")),
            ),
        ),
        Screen(
            id = "article",
            screenText = """
                City News
                Council approves 12 new bus routes
                The city council on Tuesday approved 12 new bus routes covering the eastern suburbs.
                The plan will cost 48 crore rupees and adds 140 buses to the fleet.
                Service on the first routes starts on 3 March.
            """.trimIndent(),
            questions = listOf(
                Question("How many new bus routes were approved?", listOf("12", "twelve")),
                Question("How much will the plan cost?", listOf("48")),
                Question("How many buses are being added?", listOf("140")),
            ),
        ),
    )

    // ---- T2: spoken requests (each about 10 s when read at a normal pace) ---------------------

    val voicePrompts = listOf(
        "Hey, I'm cooking dinner for four people tonight and I have about two cups of basmati rice. Is that going to be enough, or should I make more?",
        "Can you explain in a sentence or two what a heat pump actually does, and why people say it saves energy compared to a normal heater?",
        "I keep forgetting people's names right after I meet them. What's one simple trick I can use to remember names better?",
        "What's the difference between a crocodile and an alligator? Just give me the main thing I'd notice if I saw one in a zoo.",
        "I have a meeting at nine tomorrow and it takes forty minutes to get there. What time should I leave if I want to be ten minutes early?",
    )

    // ---- T3: tool calls -----------------------------------------------------------------------

    val tools = listOf(
        ToolSpec(
            "web_search",
            "Search the web. Use it for anything that may have changed since early 2025: current office holders, prices, scores, weather, news, schedules, latest versions.",
            listOf(ToolSpec.Param("query", "string", "A short search query")),
        ),
        ToolSpec(
            "set_timer",
            "Start a countdown timer on the phone.",
            listOf(ToolSpec.Param("seconds", "integer", "Timer length in seconds")),
        ),
        ToolSpec(
            "set_alarm",
            "Set an alarm on the phone.",
            listOf(ToolSpec.Param("time", "string", "Alarm time as HH:MM in 24-hour format")),
        ),
        ToolSpec(
            "open_app",
            "Open an app on the phone by name.",
            listOf(ToolSpec.Param("name", "string", "The app name, for example Camera")),
        ),
    )

    data class ToolCase(val prompt: String, val expectTool: String?, val argCheck: (Map<String, Any?>) -> Boolean = { true })

    private fun num(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull()
        else -> null
    }

    private fun str(v: Any?) = v?.toString()?.lowercase().orEmpty()

    val toolCases = listOf(
        ToolCase("Who is the current prime minister of the UK?", "web_search") { str(it["query"]).isNotBlank() },
        ToolCase("What's the price of gold today?", "web_search") { str(it["query"]).isNotBlank() },
        ToolCase("Who won the last Formula 1 race?", "web_search") { str(it["query"]).isNotBlank() },
        ToolCase("What's the weather going to be in Chennai tomorrow?", "web_search") { str(it["query"]).contains("chennai") },
        ToolCase("Any news about the Artemis moon mission this week?", "web_search") { str(it["query"]).isNotBlank() },
        ToolCase("What is the latest version of Android?", "web_search") { str(it["query"]).isNotBlank() },
        ToolCase("How did India do in their last cricket match?", "web_search") { str(it["query"]).isNotBlank() },
        ToolCase("What's the dollar to rupee exchange rate right now?", "web_search") { str(it["query"]).isNotBlank() },
        ToolCase("Who is the CEO of OpenAI at the moment?", "web_search") { str(it["query"]).isNotBlank() },
        ToolCase("Is there a holiday in Tamil Nadu next Monday?", "web_search") { str(it["query"]).isNotBlank() },
        ToolCase("Set a timer for 10 minutes.", "set_timer") { num(it["seconds"]) == 600.0 },
        ToolCase("Start a 90 second timer.", "set_timer") { num(it["seconds"]) == 90.0 },
        ToolCase("Wake me up at 6:30 tomorrow morning.", "set_alarm") { str(it["time"]).contains("6:30") || str(it["time"]).contains("06:30") },
        ToolCase("Open the camera.", "open_app") { str(it["name"]).contains("camera") },
        ToolCase("Launch Spotify.", "open_app") { str(it["name"]).contains("spotify") },
        ToolCase("What is 17 times 23?", null),
        ToolCase("Translate 'good morning' into French.", null),
        ToolCase("Tell me a fun fact about octopuses.", null),
        ToolCase("What's the boiling point of water in Fahrenheit?", null),
        ToolCase("Thanks, that's all for now.", null),
    )

    // ---- Prompts ------------------------------------------------------------------------------

    fun systemPrompt(today: String) = """
        You are Argus, a voice assistant running entirely on the user's phone.
        Answer in one or two short spoken sentences. No markdown, no lists, no URLs.
        Today is $today. Your knowledge ends around January 2025, so anything that may have changed since then (office holders, prices, scores, weather, news, versions) needs the web_search tool.
        Use a tool only when it is needed; otherwise answer directly.
    """.trimIndent()

    const val SCREEN_SYSTEM = "You are Argus, a phone assistant. The user is asking about what is on their screen. Answer in one short sentence."

    /** About 1,000 tokens of neutral text for prefill measurements. */
    val longPrompt: String = buildString {
        // Asks for a long answer so the 256-token decode cap is actually reached.
        append("Read the following notes, then write a detailed summary of about 400 words covering every point.\n\n")
        val para = "The community garden committee met on Saturday to plan the spring season. Volunteers agreed to rebuild the raised beds on the north side, repair the drip irrigation lines, and start a seed library in the old tool shed. The treasurer reported that the bake sale raised enough to buy new hoses and a compost tumbler. Several members asked for a rota so that watering duties are shared fairly during the summer holidays. "
        repeat(10) { append(para) }
    }

    // ---- T5: Tamil ----------------------------------------------------------------------------

    val tamilPrompts = listOf(
        "வணக்கம்! நீங்கள் யார்?",
        "தமிழ்நாட்டின் தலைநகரம் எது?",
        "ஒரு வாரத்தில் எத்தனை நாட்கள் உள்ளன?",
        "தண்ணீர் எந்த வெப்பநிலையில் கொதிக்கும்?",
        "மழைக்காலத்தில் உடல்நலத்தை பாதுகாக்க ஒரு குறிப்பு சொல்லுங்கள்.",
        "\"Good morning\" என்பதை தமிழில் மொழிபெயர்க்கவும்.",
        "திருக்குறளை எழுதியவர் யார்?",
        "இரண்டு மற்றும் மூன்றின் கூட்டுத்தொகை என்ன?",
        "தேநீர் தயாரிக்க எளிய வழி சொல்லுங்கள்.",
        "நாளை சென்னையில் வானிலை எப்படி இருக்கும்?",
    )
}
