package dev.argus.app.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The single gate for internet use. Every network call goes through [track], and the online
 * indicator reads [activeCalls]. Only the web_search tool (Milestone 5) is allowed to call it.
 */
class NetworkTracker {
    private val _activeCalls = MutableStateFlow(0)
    val activeCalls: StateFlow<Int> = _activeCalls.asStateFlow()

    suspend fun <T> track(block: suspend () -> T): T {
        _activeCalls.update { it + 1 }
        try {
            return block()
        } finally {
            _activeCalls.update { it - 1 }
        }
    }
}
