package dev.sago.app.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InterjectionsTest {

    @Test fun shortWordsThatStopSago() {
        for (t in listOf("Stop.", "stop", "Wait.", "Hold on.", "Sago, stop.", "Hey Sago.", "Okay stop", "Never mind.", "Enough!")) {
            assertTrue(t, Interjections.cutsIn(t))
        }
        // A cough or Sago's own words leaking back: not a reason to stop.
        for (t in listOf("", "Uh.", "In Coimbatore.", "Thank you.", "The current time is")) assertFalse(t, Interjections.cutsIn(t))
    }

    @Test fun dismissalsNeedNoAnswer() {
        for (t in listOf("Stop.", "Thanks.", "Thank you, Sago.", "Okay, thanks.", "Never mind.", "That's all.", "Cancel.", "No thanks.")) {
            assertTrue(t, Interjections.dismisses(t))
        }
        for (t in listOf("Stop the music.", "Thanks for the help, what's next?", "Cancel my alarm", "What's the weather?")) assertFalse(t, Interjections.dismisses(t))
    }

    @Test fun waitingKeepsListening() {
        assertTrue(Interjections.holds("Wait."))
        assertTrue(Interjections.holds("Hold on,"))
        assertFalse(Interjections.holds("Wait, what time is it?"))
    }
}
