package dev.argus.app.assist

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.util.Log
import dev.argus.app.engine.ArgusService

/**
 * Makes Argus selectable as the default digital assistant. The system keeps this service bound
 * while Argus holds the role, which also keeps the process (and the warm model) around.
 */
class ArgusInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        // Starting the foreground service from onReady is allowed for the assistant; it loads the model.
        runCatching { ArgusService.start(this) }.onFailure { Log.w("Argus", "Could not start the service from onReady", it) }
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
