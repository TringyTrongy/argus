package dev.argus.bench

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.argus.core.audio.Pcm
import dev.argus.core.audio.Wav
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Milestone 1 benchmark harness. Start from adb:
 *   adb shell am start -n dev.argus.bench/.BenchActivity --es suite all --es model e2b
 * suite: comma list of cold,llm,screen,voice,tools,tamil,soak or "all"; model: e2b | e4b.
 * The activity handles config changes itself, so a theme or font change can't relaunch it mid-run.
 */
class BenchActivity : ComponentActivity() {

    private val main = Handler(Looper.getMainLooper())
    private val logLines = mutableStateListOf<String>()
    private val status = mutableStateOf("Idle")
    private val capturing = mutableStateOf<String?>(null)
    private val recordingPrompt = mutableStateOf<String?>(null)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Screen captures need a visible window, even when adb starts a run on a locked phone.
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        getSystemService(KeyguardManager::class.java).requestDismissKeyguard(this, null)
        setContent {
            val screen = capturing.value
            if (screen != null) SyntheticScreen(screen) else MaterialTheme(colorScheme = darkColorScheme()) { BenchUi() }
        }
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        val suite = intent?.getStringExtra("suite") ?: return
        val args = buildMap {
            put("suite", suite)
            put("model", intent.getStringExtra("model") ?: "e2b")
            for (key in listOf("mtp", "soakMinutes", "hangoverMs", "cooldownMaxSec")) {
                intent.getStringExtra(key)?.let { put(key, it) }
            }
        }
        start(args)
    }

    private fun start(args: Map<String, String>) {
        if (!busy.compareAndSet(false, true)) {
            post("Busy; ignoring $args")
            return
        }
        thread(name = "bench") {
            try {
                BenchRunner(this, uiBridge, args).run()
            } catch (t: Throwable) {
                Log.e(TAG, "Run failed", t)
                post("FAILED: $t")
            } finally {
                busy.set(false)
            }
        }
    }

    private fun post(text: String): Boolean = main.post {
        status.value = text
        logLines += text
        if (logLines.size > 400) logLines.removeRange(0, logLines.size - 400)
    }

    private val uiBridge = object : BenchRunner.Ui {
        override fun status(text: String) {
            post(text)
        }

        override fun captureScreen(id: String, out: File): File {
            main.post { capturing.value = id }
            try {
                repeat(3) { attempt ->
                    // Let Compose lay out and draw the screen before copying the window.
                    Thread.sleep(1200L + attempt * 1000L)
                    val bitmap = copyWindow()
                    // The synthetic screens are white; a dark frame means the bench UI was still showing.
                    if (meanLuma(bitmap) > 0.6) {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        return out
                    }
                    Log.w(TAG, "Capture of $id looked dark on attempt ${attempt + 1}; retrying")
                }
                error("Screen $id never rendered; is the phone awake and unlocked?")
            } finally {
                main.post { capturing.value = null }
            }
        }
    }

    /** PixelCopy of the whole window, from a background thread. */
    private fun copyWindow(): Bitmap {
        val done = CountDownLatch(1)
        var result: Bitmap? = null
        var error: Throwable? = null
        main.post {
            try {
                val view = window.decorView
                check(view.isAttachedToWindow && view.width > 0 && view.height > 0) { "Window is not visible" }
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                PixelCopy.request(window, bitmap, { rc ->
                    if (rc == PixelCopy.SUCCESS) result = bitmap else error = IllegalStateException("PixelCopy failed: $rc")
                    done.countDown()
                }, main)
            } catch (t: Throwable) {
                error = t
                done.countDown()
            }
        }
        check(done.await(20, TimeUnit.SECONDS)) { "Screen capture timed out" }
        error?.let { throw it }
        return checkNotNull(result)
    }

    private fun meanLuma(b: Bitmap): Double {
        var sum = 0.0
        var n = 0
        for (y in 0 until b.height step maxOf(1, b.height / 64)) {
            for (x in 0 until b.width step maxOf(1, b.width / 32)) {
                val c = b.getPixel(x, y)
                sum += (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) / 255
                n++
            }
        }
        return if (n == 0) 0.0 else sum / n
    }

    // ---- Recording your own clips for T2 ------------------------------------------------------

    private fun recordClips() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!busy.compareAndSet(false, true)) return
        thread(name = "record") {
            try {
                val dir = File(getExternalFilesDir(null), "clips").apply { mkdirs() }
                Fixtures.voicePrompts.forEachIndexed { i, prompt ->
                    for (n in 3 downTo 1) {
                        main.post { recordingPrompt.value = "Clip ${i + 1}/${Fixtures.voicePrompts.size} in $n…\n\n$prompt" }
                        Thread.sleep(1000)
                    }
                    main.post { recordingPrompt.value = "● Recording ${i + 1}/${Fixtures.voicePrompts.size}: read aloud\n\n$prompt" }
                    val pcm = record(seconds = 11)
                    Wav.write(File(dir, "user-$i.wav"), pcm)
                    File(dir, "user-$i.txt").writeText(prompt)
                    post("Saved clip ${i + 1}")
                }
                post("Recorded ${Fixtures.voicePrompts.size} clips in ${dir.absolutePath}")
            } catch (t: Throwable) {
                Log.e(TAG, "Recording failed", t)
                post("Recording failed: $t")
            } finally {
                main.post { recordingPrompt.value = null }
                busy.set(false)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun record(seconds: Int): Pcm {
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4)
        val total = rate * seconds
        val shorts = ShortArray(total)
        var n = 0
        try {
            check(rec.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
            rec.startRecording()
            while (n < total) {
                val got = rec.read(shorts, n, minOf(minBuf, total - n))
                if (got <= 0) break
                n += got
            }
            rec.stop()
        } finally {
            rec.release()
        }
        return Pcm(FloatArray(n) { shorts[it] / 32768f }, rate)
    }

    private companion object {
        /** Process-wide, so a recreated activity can't start a second run. */
        val busy = AtomicBoolean(false)
    }

    // ---- UI -----------------------------------------------------------------------------------

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun BenchUi() {
        Scaffold(topBar = { TopAppBar(title = { Text("Argus Bench") }) }) { pad ->
            Column(Modifier.fillMaxSize().padding(pad).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Card(Modifier.fillMaxWidth()) {
                    Text(recordingPrompt.value ?: status.value, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { start(mapOf("suite" to "all", "model" to "e2b")) }) { Text("Run all · E2B") }
                    Button(onClick = { start(mapOf("suite" to "all", "model" to "e4b")) }) { Text("Run all · E4B") }
                }
                OutlinedButton(onClick = ::recordClips) { Text("Record my 5 voice clips") }
                val listState = rememberLazyListState()
                LaunchedEffect(logLines.size) { if (logLines.isNotEmpty()) listState.scrollToItem(logLines.size - 1) }
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    items(logLines) { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(vertical = 2.dp))
                    }
                }
            }
        }
    }
}
