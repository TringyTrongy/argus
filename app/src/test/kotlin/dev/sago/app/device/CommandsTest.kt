package dev.sago.app.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandsTest {

    @Test fun opensApps() {
        assertEquals(Command.Open("YouTube", strict = true), Commands.parse("Open YouTube."))
        assertEquals(Command.Open("WhatsApp", strict = true), Commands.parse("Hey Sago, can you open WhatsApp for me?"))
        assertEquals(Command.Open("Spotify", strict = true), Commands.parse("Please launch the Spotify app"))
        assertEquals(Command.Open("settings", strict = false), Commands.parse("go to settings"))
        assertEquals(Command.Open("wifi settings", strict = true), Commands.parse("Open wifi settings"))
    }

    @Test fun searchesInApps() {
        assertEquals(Command.SearchIn("YouTube", "cat videos"), Commands.parse("Search for cat videos on YouTube"))
        assertEquals(Command.SearchIn("YouTube", "lofi music"), Commands.parse("Open YouTube and search for lofi music"))
        assertEquals(Command.SearchIn("maps", "coffee near me"), Commands.parse("look for coffee near me on maps"))
    }

    @Test fun tapsScrollsAndTypes() {
        assertEquals(Command.Tap("Subscribe"), Commands.parse("Tap Subscribe"))
        assertEquals(Command.Tap("the search bar"), Commands.parse("Click on the search bar."))
        assertEquals(Command.Tap("the second video"), Commands.parse("Could you press the second video please"))
        assertEquals(Command.Scroll(Direction.DOWN), Commands.parse("Scroll down."))
        assertEquals(Command.Scroll(Direction.UP), Commands.parse("swipe up a bit"))
        assertEquals(Command.Type("hello there", null, submit = false), Commands.parse("Type hello there"))
        assertEquals(Command.Type("cats", "the search box", submit = true), Commands.parse("Type cats into the search box and press enter"))
    }

    @Test fun navigates() {
        assertEquals(Command.Nav(NavAction.BACK), Commands.parse("Go back."))
        assertEquals(Command.Nav(NavAction.HOME), Commands.parse("Go home"))
        assertEquals(Command.Nav(NavAction.HOME), Commands.parse("Close this app"))
        assertEquals(Command.Nav(NavAction.NOTIFICATIONS), Commands.parse("Show my notifications"))
        assertEquals(Command.Nav(NavAction.SCREENSHOT), Commands.parse("Take a screenshot"))
        assertEquals(Command.Nav(NavAction.RECENTS), Commands.parse("show recent apps"))
        assertEquals(Command.Nav(NavAction.HOME), Commands.parse("Hey Sago, go back to the home screen"))
        assertEquals(Command.Nav(NavAction.HOME), Commands.parse("Take me home."))
        assertEquals(Command.Nav(NavAction.HOME), Commands.parse("Go to the home screen"))
        assertEquals(Command.Nav(NavAction.HOME), Commands.parse("Home screen"))
        assertEquals(Command.Nav(NavAction.BACK), Commands.parse("Go back to the previous page"))
        assertEquals(Command.Nav(NavAction.BACK), Commands.parse("Can you go back?"))
    }

    @Test fun plays() {
        assertEquals(Command.Tap("the second video", play = true), Commands.parse("Play the second video"))
        assertEquals(Command.Tap("the first one", play = true), Commands.parse("Hey Sago, play the first one"))
        assertEquals(Command.SearchIn("Spotify", "Imagine Dragons"), Commands.parse("Play Imagine Dragons on Spotify"))
        assertEquals(Command.Play("despacito"), Commands.parse("Play despacito"))
        assertEquals(Command.Play("some lofi music"), Commands.parse("Can you play me some lofi music?"))
        assertNull(Commands.parse("Play a game with me"))
        assertNull(Commands.parse("Who will play in the final?"))
    }

    @Test fun leavesQuestionsAlone() {
        for (q in listOf(
            "What time does the shop open?", "Is the pharmacy open now?", "Who won the last Formula One race?",
            "Type 2 diabetes symptoms", "What are the types of clouds?", "Start a timer for five minutes",
            "Press release about the new iPhone", "Tell me about the open source movement", "What's on my screen?",
            "Write a poem about the sea", "How do I go back to sleep?", "When should I go home?", "Is it time to go home?",
        )) {
            val c = Commands.parse(q)
            assertTrue("$q -> $c", c == null || (c is Command.Open && !c.strict))
        }
        assertNull(Commands.parse("Start a timer for five minutes"))
    }

    @Test fun knowsQuestionsAboutTheScreen() {
        for (q in listOf("What's on my screen?", "Explain what I'm looking at", "What do you see?", "Describe this page", "What does this say?", "What is this?")) {
            assertTrue(q, Commands.aboutScreen(q))
        }
        for (q in listOf("What's the weather?", "Who is the prime minister?", "What is this year's Diwali date?")) assertFalse(q, Commands.aboutScreen(q))
        assertTrue(Commands.namesScreen("What's on my screen"))
        assertFalse(Commands.namesScreen("What does this say?"))
    }
}

class MatchTest {

    @Test fun findsSpokenNames() {
        assertEquals(100, Match.score("YouTube", "YouTube"))
        assertTrue(Match.score("you tube", "YouTube") >= 78)
        assertTrue(Match.score("what's app", "WhatsApp") >= 78)
        assertTrue(Match.score("subscribe button", "Subscribe") >= 90)
        assertTrue(Match.score("play store", "Google Play Store") >= 78)
        assertTrue(Match.score("spotify", "Spotify: Music and Podcasts") >= 78)
        assertTrue(Match.score("instagram", "Instagam") >= 78)
        assertTrue(Match.score("search bar", "Search YouTube") < 75)
        assertEquals(0, Match.score("calculator", "Camera"))
    }

    @Test fun picksTheBestApp() {
        val apps = listOf("Camera", "Calculator", "Calendar", "Google Play Store", "Play Games", "YouTube", "YouTube Music", "Settings")
        assertEquals("YouTube", Match.best("YouTube", apps) { it })
        assertEquals("YouTube Music", Match.best("youtube music", apps) { it })
        assertEquals("Google Play Store", Match.best("play store", apps) { it })
        assertEquals("Calendar", Match.best("calender", apps) { it })
        assertNull(Match.best("snapchat", apps) { it })
    }
}
