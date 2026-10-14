package dev.sago.app.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import dev.sago.core.speech.SileroVad

/**
 * Microphone at 16 kHz mono through the VOICE_COMMUNICATION source (echo-cancelled), delivered as
 * float frames of [SileroVad.WINDOW] samples on a dedicated thread. [onFrame] must return quickly.
 * The wake word hands its running capture to the voice loop, so nothing said after "Hey Sago" is lost.
 */
class MicCapture(private val onFrame: (FloatArray) -> Unit) {

    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission") // callers check RECORD_AUDIO first
    fun start() {
        if (running) return
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, FRAME * 2 * 8),
        )
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
        val aec = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
        val ns = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null
        Log.i(TAG, "Mic: echo canceller ${aec != null}, noise suppressor ${ns != null}")
        // Android feeds silence to an app while another one has the mic (a call, the camera, another
        // assistant). Say so in the log: it looks exactly like a wake word that never hears anything.
        var silenced = false
        rec.registerAudioRecordingCallback({ it.run() }, object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                val mine = configs.firstOrNull { it.clientAudioSessionId == rec.audioSessionId } ?: return
                if (mine.isClientSilenced != silenced) {
                    silenced = mine.isClientSilenced
                    Log.w(TAG, if (silenced) "Mic silenced by Android: another app is using it" else "Mic live again")
                }
            }
        })
        running = true
        thread = Thread({
            val shorts = ShortArray(FRAME)
            try {
                rec.startRecording()
                while (running) {
                    var n = 0
                    while (n < FRAME && running) {
                        val got = rec.read(shorts, n, FRAME - n)
                        if (got < 0) error("AudioRecord.read returned $got")
                        n += got
                    }
                    if (!running) break
                    onFrame(FloatArray(FRAME) { shorts[it] / 32768f })
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Mic capture stopped", t)
            } finally {
                runCatching { rec.stop() }
                aec?.release()
                ns?.release()
                rec.release()
            }
        }, "sago-mic").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    companion object {
        const val RATE = 16000
        const val FRAME = SileroVad.WINDOW
        private const val TAG = "Sago"
    }
}
