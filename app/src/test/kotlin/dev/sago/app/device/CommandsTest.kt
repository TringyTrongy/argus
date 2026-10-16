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
            "Type 2 diabetes symptoms", "What are the types of clouds?", "Start a new chapter",
            "Press release about the new iPhone", "Tell me about the open source movement", "What's on my screen?",
            "Write a poem about the sea", "How do I go back to sleep?", "When should I go home?", "Is it time to go home?",
        )) {
            val c = Commands.parse(q)
            assertTrue("$q -> $c", c == null || (c is Command.Open && !c.strict))
        }
        assertNull(Commands.parse("Start a new chapter"))
        assertNull(Commands.parse("What's the battery life of the iPhone 15?"))
        assertNull(Commands.parse("How do I turn on Bluetooth on my laptop?"))
    }

    @Test fun controlsThePhone() {
        assertEquals(Command.Timer(300), Commands.parse("Set a timer for 5 minutes."))
        assertEquals(Command.Timer(300), Commands.parse("Hey Sago, start a five minute timer"))
        assertEquals(Command.Timer(5400), Commands.parse("timer for 1 hour and 30 minutes"))
        assertEquals(Command.Alarm(Spoken.Time(6, 30, false), morning = false), Commands.parse("Set an alarm for 6:30 a.m."))
        assertEquals(Command.Alarm(Spoken.Time(7, 0, null), morning = true), Commands.parse("Wake me up at 7"))
        assertEquals(Command.Alarm(Spoken.Time(7, 0, false), morning = true), Commands.parse("Set an alarm for 7 tomorrow morning"))
        assertEquals(Command.Torch(true), Commands.parse("Turn on the flashlight"))
        assertEquals(Command.Torch(false), Commands.parse("turn the torch off please"))
        assertEquals(Command.Volume(up = true), Commands.parse("Turn up the volume"))
        assertEquals(Command.Volume(up = false), Commands.parse("Volume down."))
        assertEquals(Command.Volume(percent = 50), Commands.parse("Set the volume to 50%"))
        assertEquals(Command.Toggle(Radio.BLUETOOTH, true), Commands.parse("Turn on Bluetooth"))
        assertEquals(Command.Toggle(Radio.WIFI, false), Commands.parse("Switch wifi off"))
        assertEquals(Command.Toggle(Radio.AIRPLANE, true), Commands.parse("Enable airplane mode"))
        assertEquals(Command.Battery, Commands.parse("How much battery do I have?"))
        assertEquals(Command.Battery, Commands.parse("What's my battery level?"))
    }

    @Test fun remindsAndOwnsUpToWhatItCantDo() {
        assertEquals(Command.Alarm(Spoken.Time(5, 0, null), morning = false, label = "call mom"), Commands.parse("Remind me to call mom at 5"))
        assertEquals(Command.Alarm(Spoken.Time(6, 30, true), morning = false, label = "take my medicine"), Commands.parse("Set a reminder for 6:30 pm to take my medicine"))
        assertEquals(Command.Timer(600, label = "check the oven"), Commands.parse("Remind me in 10 minutes to check the oven"))
        assertEquals(Command.Timer(1200, label = "stretch"), Commands.parse("remind me to stretch in 20 minutes"))
        assertEquals(Command.Cannot("make calls"), Commands.parse("Call mom"))
        assertEquals(Command.Cannot("send messages"), Commands.parse("Text John that I'm running late"))
        assertEquals(Command.Switch("the lights", true), Commands.parse("Turn on the lights"))
        assertEquals(Command.Switch("captions", false), Commands.parse("turn captions off"))
        assertNull(Commands.parse("Call me back later, ok?")?.takeIf { it is Command.Cannot })
    }

    @Test fun commandMode() {
        assertEquals(Command.Control(true), Commands.parse("Hey Sago, command."))
        assertEquals(Command.Control(true), Commands.parse("Command mode"))
        assertEquals(Command.Control(true), Commands.parse("Start command mode"))
        // In it: the keyword again, or "done", ends it; everything else is something to do.
        assertEquals(Command.Control(false), Commands.parse("Command.", commandMode = true))
        assertEquals(Command.Control(false), Commands.parse("Done.", commandMode = true))
        assertEquals(Command.Control(false), Commands.parse("Exit command mode", commandMode = true))
        assertEquals(Command.SearchHere("lofi songs", sure = true), Commands.parse("find lofi songs", commandMode = true))
        assertEquals(Command.Unclear("like this video"), Commands.parse("like this video", commandMode = true))
        // A question in command mode is still answered.
        assertNull(Commands.parse("What's the weather tomorrow?", commandMode = true))
        // Outside it, "done" and "stop" are not commands.
        assertNull(Commands.parse("Done."))
    }

    @Test fun knowsQuestionsForTheCamera() {
        for (q in listOf(
            "What's in front of me?", "Describe my surroundings", "What am I holding?", "Hey Sago, what is this thing in my hand?",
            "Read this label for me", "Look around and tell me what you see", "What's around me?", "Use the camera and tell me what this is",
            "What is this bottle?", "Describe this room", "What am I looking at in front of me?",
        )) assertTrue(q, Commands.aboutSurroundings(q))
        // Bare questions depend on whether the RealSense is plugged in (looksAround); naming the screen is the screen.
        for (q in listOf(
            "What am I looking at?", "What's on my screen?", "What do you see?", "What is this?", "What's in front of me on the screen?",
            "Read this message", "What's the room temperature?", "Read this page",
        )) assertFalse(q, Commands.aboutSurroundings(q))
        assertTrue(Commands.aboutScreen("What am I looking at?"))
        for (q in listOf("What am I looking at?", "What do you see?", "What's this?", "Hey Sago, what can you see?", "What am I seeing")) {
            assertTrue(q, Commands.looksAround(q))
        }
        for (q in listOf("What's on my screen?", "What am I looking at on the screen?", "What do you see in this app?", "What's this page?", "What's the weather?")) {
            assertFalse(q, Commands.looksAround(q))
        }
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
