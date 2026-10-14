package dev.sago.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakePhraseTest {

    @Test fun hearsTheNameAfterAGreeting() {
        for (t in listOf("Hey Sago.", "hey, sago", "Hi Sago what's up", "Okay Sego.", "A Sago.", "Hey say go", "Hey saga",
            // How Moonshine wrote the owner's first two attempts on the phone.
            "Isago.", "He's a go.",
            // How Parakeet wrote the owner's "Hey Sago" once on the phone.
            "Here, Sago.", "His ago.", "Hesago.", "Que sago.")) {
            assertTrue(t, WakePhrase.heard(t))
        }
    }

    @Test fun ignoresTheNameAloneAndOtherWords() {
        for (t in listOf("Sago is a starch.", "So go ahead.", "Hey there.", "Hey Sagar.", "Hey Siri", "Hey Google", "Hello Santa", "Okay, so go ahead.", "What a saga.",
            "He's a good one.", "This a good idea", "It's a go.",
            "How do I make a sago pudding?", "Hey Sam, go get your shoes", "Okay Sal, go ahead", "Hey, saw go", "")) {
            assertFalse(t, WakePhrase.heard(t))
        }
    }

    @Test fun takesTheBareNameOnlyWhenItIsAllThatWasSaid() {
        assertTrue(WakePhrase.isBareName("Sago,"))
        assertTrue(WakePhrase.isBareName("Sago."))
        assertFalse(WakePhrase.isBareName("Sago is a starch."))
        assertFalse(WakePhrase.isBareName("Saga."))
    }

    @Test fun stripsTheLeadingPhrase() {
        assertEquals("what's the time?", WakePhrase.strip("Hey Sago, what's the time?"))
        assertEquals("open the camera", WakePhrase.strip("um, okay sago open the camera"))
        assertEquals("", WakePhrase.strip("Hey, Sago."))
        assertEquals("What's the weather?", WakePhrase.strip("What's the weather?"))
        assertEquals("what's the time?", WakePhrase.strip("He's a go, what's the time?"))
        assertEquals("Is a sago palm poisonous?", WakePhrase.strip("Is a sago palm poisonous?"))
        // After a wake, the talk before the phrase (a TV, someone else) goes, however long it was.
        assertEquals("what's the time?", WakePhrase.strip("and then the match went on for hours, hey Sago, what's the time?", Int.MAX_VALUE))
    }

    @Test fun keepsAMentionLaterInTheQuestion() {
        val q = "Can you tell me what the phrase from the film hey sago means"
        assertEquals(q, WakePhrase.strip(q))
    }

    @Test fun logsOnlyNearMissesNotOrdinaryTalk() {
        assertTrue(WakePhrase.nearMiss("Sago, what's the time?"))
        assertTrue(WakePhrase.nearMiss("Hey Sagar."))
        // Both were logged from the room on the phone before this rule.
        assertFalse(WakePhrase.nearMiss("We're not all the same."))
        assertFalse(WakePhrase.nearMiss("I'm going to go to the bathroom."))
        assertFalse(WakePhrase.nearMiss("It was a good page."))
    }

    @Test fun stripsAPhraseSpeltWithoutTheNameBias() {
        assertEquals("what's the time?", WakePhrase.stripLoose("Hey Sego, what's the time?"))
        assertEquals("What's the weather?", WakePhrase.stripLoose("What's the weather?"))
        assertEquals("Hey Tom, call me.", WakePhrase.stripLoose("Hey Tom, call me."))
    }

    @Test fun tidiesParakeetSpellings() {
        assertEquals("What's the weather in Chennai tomorrow?", WakePhrase.tidy("What's the weather in Chennai to morrow?"))
        assertEquals("What's \$100 in rupees", WakePhrase.tidy("What's\$100 in rupees"))
        assertEquals("I want to dance tonight", WakePhrase.tidy("I want to dance to night"))
        assertEquals("Go to Mumbai today", WakePhrase.tidy("Go to Mumbai today"))
    }

    @Test fun recognisesAWakePhraseFragment() {
        assertTrue(WakePhrase.isOnlyWake("Sago."))
        assertTrue(WakePhrase.isOnlyWake("Hey."))
        assertFalse(WakePhrase.isOnlyWake("Sago, what's the time?"))
        assertFalse(WakePhrase.isOnlyWake(""))
    }
}
