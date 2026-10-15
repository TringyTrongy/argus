package dev.sago.app.voice

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Command mode, for driving the phone by voice: started by the keyword ("Hey Sago, command"), Sago
 * keeps listening after each reply with no "Hey Sago" between, takes everything said as something to
 * do on the phone, and shows a small bubble at the edge of the screen in place of the overlay, which
 * covered most of the app. Saying "command" again, "done" or "exit", tapping the bubble, the screen
 * going off, or half a minute of quiet ends it.
 */
object ControlMode {
    private const val TAG = "Sago"

    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    /** When command mode last began (System.currentTimeMillis): the bubble shows only replies since. */
    @Volatile var since = 0L
        private set

    /** The same moment, on the voice loop's clock (System.nanoTime), for the quiet timeout. */
    @Volatile var sinceNs = 0L
        private set

    fun enter() {
        if (_active.value) return
        since = System.currentTimeMillis()
        sinceNs = System.nanoTime()
        _active.value = true
        Log.i(TAG, "Command mode on")
    }

    fun exit(why: String) {
        if (!_active.value) return
        _active.value = false
        Log.i(TAG, "Command mode off: $why")
    }

    /** Silence that ends command mode: the mic isn't left open for long by accident. */
    const val IDLE_MS = 30_000L
}
