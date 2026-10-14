package dev.sago.app.voice

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.VibrationEffect
import android.os.VibratorManager

/**
 * "I heard you" when the wake word fires, for when nobody is looking: a short tone, and a tap of
 * the vibration motor that still comes through with the phone on silent or face down.
 */
object Earcon {
    fun wake(context: Context) {
        runCatching {
            context.getSystemService(VibratorManager::class.java).defaultVibrator
                .vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
        }
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 120)
            Thread { Thread.sleep(300); tone.release() }.start()
        }
    }
}
