package dev.argus.bench

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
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
import kotlin.concurrent.thread

/**
 * Milestone 1 benchmark harness. Start from adb:
 *   adb shell am start -n dev.argus.bench/.BenchActivity --es suite all --es model e2b
 * suite: comma list of cold,llm,screen,voice,tools,tamil,soak or "all"; model: e2b | e4b.
 */
class BenchActivity : ComponentActivity() {

    private val main = Handler(Looper.getMainLooper())
    private val logLines = mutableStateListOf<String>()
    private val status = mutableStateOf("Idle")
    private val capturing = mutableStateOf<String?>(null)
    private val recordingPrompt = mutableStateOf<String?>(null)
    @Volatile private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            val screen = capturing.value
            if (screen != null) SyntheticScreen(screen) else MaterialTheme(colorScheme = darkColorScheme()) { BenchUi() }
        }
        handle(intent)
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
            intent.getStringExtra("soakMinutes")?.let { put("soakMinutes", it) }
            intent.getStringExtra("hangoverMs")?.let { put("hangoverMs", it) }
        }
        start(args)
    }

    private fun start(args: Map<String, String>) {
        if (busy) {
            post("Busy; ignoring $args")
            return
        }
        busy = true
        thread(name = "bench") {
            try {
                BenchRunner(this, uiBridge, args).run()
            } catch (t: Throwable) {
                Log.e(TAG, "Run failed", t)
                post("FAILED: $t")
            } finally {
                busy = false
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
            val done = CountDownLatch(1)
            var error: Throwable? = null
            main.post { capturing.value = id }
            // Let Compose lay out and draw the screen before copying the window.
            Thread.sleep(1200)
            main.post {
                val view = window.decorView
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                PixelCopy.request(window, bitmap, { result ->
                    try {
                        check(result == PixelCopy.SUCCESS) { "PixelCopy failed: $result" }
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    } catch (t: Throwable) {
                        error = t
                    } finally {
                        capturing.value = null
                        done.countDown()
                    }
                }, main)
            }
            check(done.await(20, TimeUnit.SECONDS)) { "Screen capture timed out" }
            error?.let { throw it }
            return out
        }
    }

    // ---- Recording your own clips for T2 ------------------------------------------------------

    private fun recordClips() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (busy) return
        busy = true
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
            } finally {
                main.post { recordingPrompt.value = null }
                busy = false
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
        rec.startRecording()
        var n = 0
        while (n < total) {
            val got = rec.read(shorts, n, minOf(minBuf, total - n))
            if (got <= 0) break
            n += got
        }
        rec.stop()
        rec.release()
        return Pcm(FloatArray(n) { shorts[it] / 32768f }, rate)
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
