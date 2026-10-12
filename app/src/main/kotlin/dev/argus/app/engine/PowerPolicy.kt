package dev.argus.app.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the phone's battery and temperature allow Argus to do right now. */
data class PowerState(
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val powerSave: Boolean = false,
    val batteryPct: Int = 100,
    val charging: Boolean = false,
) {
    /** Too hot: no always-on listening, and the model should not run long turns. */
    val hot: Boolean get() = thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    val warm: Boolean get() = thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
    /** So hot the model should not run at all. */
    val critical: Boolean get() = thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL
    val batteryLow: Boolean get() = !charging && batteryPct in 0..15

    /** "Hey Argus" listens all the time, so it pauses when the phone is hot, saving power or nearly flat. */
    val wakeWordAllowed: Boolean get() = !hot && !powerSave && !batteryLow

    /** Why always-on listening is paused, for the UI; null when it isn't. */
    val wakePauseReason: String?
        get() = when {
            hot -> "the phone is hot"
            powerSave -> "Battery Saver is on"
            batteryLow -> "the battery is low"
            else -> null
        }
}

/** Watches thermal status, Battery Saver and battery level. */
class PowerPolicy(context: Context) {

    private val pm = context.getSystemService(PowerManager::class.java)
    private val _state = MutableStateFlow(PowerState())
    val state: StateFlow<PowerState> = _state.asStateFlow()

    init {
        _state.value = _state.value.copy(thermalStatus = pm.currentThermalStatus, powerSave = pm.isPowerSaveMode)
        pm.addThermalStatusListener(context.mainExecutor) { status -> _state.value = _state.value.copy(thermalStatus = status) }
        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    when (intent.action) {
                        PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> _state.value = _state.value.copy(powerSave = pm.isPowerSaveMode)
                        Intent.ACTION_BATTERY_CHANGED -> {
                            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                            _state.value = _state.value.copy(batteryPct = if (level >= 0) level * 100 / scale else 100, charging = plugged)
                        }
                    }
                }
            },
            IntentFilter().apply {
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                addAction(Intent.ACTION_BATTERY_CHANGED)
            },
            Context.RECEIVER_NOT_EXPORTED,
        )
    }
}
