package dev.sago.app.net

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class FreshnessRouterTest {
    private val today = LocalDate.of(2026, 10, 12)
    private fun route(q: String, screen: Boolean = false) = FreshnessRouter.route(q, screen, today)

    @Test fun `volatile facts force a search`() {
        listOf(
            "Will it rain in Chennai this evening?",
            "Who won the match last night?",
            "What's the gold rate today",
            "Who is the current chief minister of Tamil Nadu",
            "Any news about the metro?",
            "What happened in the 2026 election",
        ).forEach { assertEquals(it, Route.FORCE, route(it)) }
    }

    @Test fun `asking to search always searches`() {
        assertEquals(Route.FORCE, route("Search for biryani places near Mylapore"))
        assertEquals(Route.FORCE, route("look up the train timings", screen = true))
    }

    @Test fun `actions, maths, chit-chat and the screen never search`() {
        listOf("Set a timer for ten minutes", "What is 18 * 24", "hello there", "Translate good morning to Tamil", "Open YouTube")
            .forEach { assertEquals(it, Route.FORBID, route(it)) }
        assertEquals(Route.FORBID, route("What does this error mean?"))
        assertEquals(Route.FORBID, route("Who won?", screen = true))
    }

    @Test fun `timeless questions are left to the model`() {
        listOf("How long do I boil an egg for a soft yolk", "What's the difference between a crocodile and an alligator", "Explain how a heat pump works")
            .forEach { assertEquals(it, Route.AMBIGUOUS, route(it)) }
    }

    @Test fun `old years do not force a search`() {
        assertEquals(Route.AMBIGUOUS, route("What happened in 1998 in cricket"))
    }

    @Test fun `recency follows the cues`() {
        assertEquals(Recency.DAY, FreshnessRouter.recency("weather tomorrow morning? and today"))
        assertEquals(Recency.WEEK, FreshnessRouter.recency("latest phone launches"))
        assertEquals(null, FreshnessRouter.recency("who wrote Ponniyin Selvan"))
    }

    @Test fun `queries drop the preamble and stay short`() {
        assertEquals("what's the weather in Chennai", FreshnessRouter.query("Hey Sago, can you tell me what's the weather in Chennai?"))
        assertEquals(12, FreshnessRouter.query((1..30).joinToString(" ") { "w$it" }).split(" ").size)
    }

    @Test fun searchesForAnnouncementsAndNewVersions() {
        assertEquals(Route.FORCE, FreshnessRouter.route("What did the RBI announce in its latest monetary policy?"))
        assertEquals(Route.FORCE, FreshnessRouter.route("What are the main new features in Android 17?"))
        assertEquals(Route.FORCE, FreshnessRouter.route("What are the specs of the iPhone 18?"))
    }
}
