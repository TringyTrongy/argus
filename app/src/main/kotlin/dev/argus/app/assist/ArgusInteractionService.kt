package dev.argus.app.assist

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.util.Log
import dev.argus.app.engine.ArgusService
import dev.argus.app.graph

/**
 * Makes Argus selectable as the default digital assistant. The system keeps this service bound
 * while Argus holds the role, which also keeps the process (and the warm model) around.
 */
class ArgusInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        instance = this
        // The assistant may start a foreground service from onReady, microphone type included
        // (exempt from the while-in-use rule), which is what keeps "Hey Argus" listening.
        runCatching { ArgusService.start(this, wake = graph.settings.wakeWord.value) }
            .onFailure { Log.w("Argus", "Could not start the service from onReady", it) }
    }

    override fun onShutdown() {
        instance = null
        super.onShutdown()
    }

    companion object {
        /** Set while Argus is the active assistant; lets the wake word open the overlay. */
        @Volatile var instance: ArgusInteractionService? = null
            private set
    }
}

/** Creates the overlay session for each power-button long press. */
class ArgusSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = ArgusSession(this)
}

/**
 * The platform requires an assistant to name a recognition service. Argus does its own speech
 * recognition inside the session, so this one never recognises anything.
 */
class StubRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        listener?.error(android.speech.SpeechRecognizer.ERROR_CLIENT)
    }
    override fun onCancel(listener: Callback?) = Unit
    override fun onStopListening(listener: Callback?) = Unit
}
