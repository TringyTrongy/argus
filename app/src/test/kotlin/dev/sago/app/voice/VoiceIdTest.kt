package dev.sago.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceIdTest {

    private fun flags(s: String) = BooleanArray(s.length) { s[it] == '#' }

    @Test fun cutsAtPausesOnly() {
        // A quarter-second pause (8 frames) or longer separates stretches; shorter ones don't.
        assertEquals(listOf(0..2, 13..15), VoiceId.segments(flags("###..........###")))
        assertEquals(listOf(0..10), VoiceId.segments(flags("###.....###")))
        assertEquals(emptyList<IntRange>(), VoiceId.segments(flags("......")))
    }

    @Test fun shortStretchesGoWithTheirNeighbour() {
        val runs = listOf(0..40, 50..55, 70..120, 130..133)
        // The owner, a short "um", someone else, a short word after them.
        assertEquals(listOf(true, true, false, false), VoiceId.decide(listOf(0.8f, null, 0.3f, null), runs))
        assertNull(VoiceId.decide(listOf(null, null), listOf(0..5, 20..25)))
    }

    @Test fun keepsOnlyTheOwnersStretches() {
        val frames = List(80) { FloatArray(512) { _ -> it.toFloat() } }
        val speech = flags("#".repeat(35) + ".".repeat(10) + "#".repeat(35))
        // The second stretch (frames 45 to 79) is someone else's; the first keeps three frames of context.
        val kept = VoiceId.keep(frames, speech, similarity = { x -> if (x[0] < 40f) 0.8f else 0.2f }, threshold = { 0.5f })!!
        assertEquals((0..37).map { it.toFloat() }, kept.map { it[0] })
        assertNull(VoiceId.keep(frames, speech, similarity = { 0.9f }, threshold = { 0.5f }))
        assertEquals(0, VoiceId.keep(frames, speech, similarity = { 0.1f }, threshold = { 0.5f })!!.size)
    }
}
