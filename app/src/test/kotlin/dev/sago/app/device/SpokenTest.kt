package dev.sago.app.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalTime

class SpokenTest {

    @Test fun readsNumbers() {
        assertEquals(5, Spoken.number("5"))
        assertEquals(25, Spoken.number("twenty five"))
        assertEquals(25, Spoken.number("twenty-five"))
        assertEquals(1, Spoken.number("a"))
        assertNull(Spoken.number("lots"))
    }

    @Test fun readsLengthsOfTime() {
        assertEquals(300, Spoken.duration("5 minutes"))
        assertEquals(300, Spoken.duration("five minutes."))
        assertEquals(5400, Spoken.duration("1 hour and 30 minutes"))
        assertEquals(1800, Spoken.duration("half an hour"))
        assertEquals(90, Spoken.duration("90 seconds"))
        assertEquals(3600, Spoken.duration("an hour"))
        assertEquals(150, Spoken.duration("2 and a half minutes"))
        assertEquals(300, Spoken.duration("5 minute"))
        assertNull(Spoken.duration("5 minutes to midnight"))
        assertNull(Spoken.duration("my pasta"))
    }

    @Test fun saysLengthsBack() {
        assertEquals("5 minutes", Spoken.say(300))
        assertEquals("1 hour and 30 minutes", Spoken.say(5400))
        assertEquals("1 minute and 30 seconds", Spoken.say(90))
    }

    @Test fun readsClockTimes() {
        assertEquals(Spoken.Time(6, 30, false), Spoken.time("6:30 a.m."))
        assertEquals(Spoken.Time(7, 0, null), Spoken.time("7"))
        assertEquals(Spoken.Time(7, 0, true), Spoken.time("7 pm"))
        assertEquals(Spoken.Time(7, 30, null), Spoken.time("seven thirty"))
        assertEquals(Spoken.Time(18, 45, true), Spoken.time("18:45"))
        assertEquals(Spoken.Time(6, 0, false), Spoken.time("6 tomorrow morning"))
        assertEquals(Spoken.Time(12, 0, true), Spoken.time("noon"))
        assertNull(Spoken.time("dinner"))
    }

    @Test fun picksTheNextOfAmAndPm() {
        val evening = LocalTime.of(15, 0)
        assertEquals(LocalTime.of(19, 0), Spoken.resolve(Spoken.Time(7, 0, null), evening))
        assertEquals(LocalTime.of(7, 0), Spoken.resolve(Spoken.Time(7, 0, null), LocalTime.of(0, 12)))
        assertEquals(LocalTime.of(7, 0), Spoken.resolve(Spoken.Time(7, 0, null), evening, morning = true))
        assertEquals(LocalTime.of(6, 30), Spoken.resolve(Spoken.Time(6, 30, false), evening))
        assertEquals(LocalTime.of(0, 0), Spoken.resolve(Spoken.Time(12, 0, false), evening))
    }
}
