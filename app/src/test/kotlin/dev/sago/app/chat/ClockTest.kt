package dev.sago.app.chat

import dev.sago.app.net.FreshnessRouter
import dev.sago.app.net.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class ClockTest {
    private val now = ZonedDateTime.of(2026, 10, 14, 15, 59, 0, 0, ZoneId.of("Asia/Kolkata"))

    @Test fun answersTheTimeHere() {
        val p = Clock.preface("What's the time?", now)!!
        assertTrue(p, "3:59 PM on Wednesday, 14 October 2026" in p)
    }

    @Test fun worksOutTheTimeInACity() {
        val p = Clock.preface("What time is it in London?", now)!!
        assertTrue(p, "In London it is 11:29 AM" in p)
        assertTrue(Clock.preface("what's the time in New York right now", now)!!.contains("In New York it is 6:29 AM"))
        assertTrue(Clock.preface("What time is it in the UK?", now)!!.contains("11:29 AM"))
    }

    @Test fun answersTheDate() {
        assertTrue(Clock.preface("What day is it today?", now)!!.contains("Wednesday, 14 October 2026"))
    }

    @Test fun answersPlainQuestionsItself() {
        assertEquals("It's 3:59 PM.", Clock.answer("Hey Sago, what's the time?", now))
        assertEquals("It's 3:59 PM.", Clock.answer("Can you tell me the time please", now))
        assertEquals("It's 11:29 AM in London.", Clock.answer("What time is it in London?", now))
        assertEquals("It's Wednesday, 14 October 2026.", Clock.answer("What's the date today?", now))
        assertEquals("It's Wednesday.", Clock.answer("What day is it?", now))
        assertNull(Clock.answer("What time is it in Narnia?", now))
        assertNull(Clock.answer("What day was 5 March 1990?", now))
        assertNull(Clock.answer("What time does the match start?", now))
    }

    @Test fun saysWhatSagoCanDo() {
        assertTrue(Capabilities.answer("Hey Sago, what can you do?", screenControl = true)!!.contains("timers"))
        assertTrue(Capabilities.answer("Help", screenControl = false)!!.contains("screen control"))
        assertNull(Capabilities.answer("What can you do about a headache?", screenControl = true))
    }

    @Test fun leavesOtherQuestionsAlone() {
        assertNull(Clock.preface("What's the weather today?", now))
        assertNull(Clock.preface("How long does rice take to cook?", now))
    }

    @Test fun neverSearchesForTheTime() {
        assertEquals(Route.FORBID, FreshnessRouter.route("What's the time now?"))
        assertEquals(Route.FORBID, FreshnessRouter.route("What time is it in Tokyo right now?"))
    }
}
