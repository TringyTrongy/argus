package dev.argus.app.voice

import android.media.AudioManager
import android.media.ToneGenerator

/** A short tone that says "I heard you" when the wake word fires, for when nobody is looking. */
object Earcon {
    fun wake() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 120)
            Thread { Thread.sleep(300); tone.release() }.start()
        }
    }
}
