package dev.sago.app.device

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.provider.AlarmClock
import android.util.Log
import java.time.LocalTime
import kotlin.math.roundToInt

/** The phone's own things Sago can do without the screen: timers, alarms, the torch, volume, battery. */
class Phone(private val context: Context) {

    /** Starts a timer in the clock app without opening it; [label] shows when it rings ("check the oven"). */
    fun timer(seconds: Int, label: String? = null): Boolean = start(
        Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .apply { label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it.replaceFirstChar(Char::uppercase)) } },
    )

    /** Sets an alarm in the clock app without opening it; [label] makes it a reminder ("call mom"). */
    fun alarm(at: LocalTime, label: String? = null): Boolean = start(
        Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, at.hour).putExtra(AlarmClock.EXTRA_MINUTES, at.minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .apply { label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it.replaceFirstChar(Char::uppercase)) } },
    )

    /** The torch needs no camera permission: Android lets any app switch it. */
    fun torch(on: Boolean): Boolean = runCatching {
        val cm = context.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: return false
        cm.setTorchMode(id, on)
    }.onFailure { Log.w(TAG, "Torch failed", it) }.isSuccess

    /**
     * Two volume-key steps [up] or down, or as near [percent] of the full media volume as steps go;
     * the new level in percent. Steps, not setStreamVolume: OnePlus refuses that to apps without a
     * permission of its own ("do not have setStreamVolume Permission").
     */
    fun volume(up: Boolean?, percent: Int?): Int {
        val am = context.getSystemService(AudioManager::class.java)
        val s = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(s)
        fun step(raise: Boolean) = am.adjustStreamVolume(s, if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
        if (percent == null) repeat(STEPS) { step(up == true) }
        else {
            val target = (max * percent / 100.0).roundToInt()
            // Toward the target until it is reached or a step stops changing anything.
            repeat(MAX_STEPS) {
                val now = am.getStreamVolume(s)
                if (now == target) return@repeat
                val raise = now < target
                step(raise)
                val after = am.getStreamVolume(s)
                if (after == now || (raise && after >= target) || (!raise && after <= target)) return am.getStreamVolume(s) * 100 / max
            }
        }
        return am.getStreamVolume(s) * 100 / max
    }

    /** "Your battery is at 64%, charging, full in about 40 minutes." */
    fun battery(): String {
        val bm = context.getSystemService(BatteryManager::class.java)
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (!bm.isCharging) return "Your battery is at $pct%."
        val fullMs = bm.computeChargeTimeRemaining()
        val full = if (fullMs > 60_000) ", full in about ${Spoken.say(((fullMs / 60_000 + 4) / 5 * 5 * 60).toInt())}" else ""
        return "Your battery is at $pct%, charging$full."
    }

    private fun start(intent: Intent): Boolean = runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { Log.w(TAG, "Couldn't start ${intent.action}", it) }.isSuccess

    private companion object {
        const val TAG = "Sago"
        const val STEPS = 2
        const val MAX_STEPS = 40
    }
}
