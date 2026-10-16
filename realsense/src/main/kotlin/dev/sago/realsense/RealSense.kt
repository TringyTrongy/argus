package dev.sago.realsense

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer

/**
 * The Intel RealSense depth camera (a D455) on the phone's USB-C port: finding it, getting Android's
 * permission for it, and streaming its colour and depth pictures while something needs them.
 *
 * Streaming runs only while held: the feed screen holds it while it is on screen, and a still for a
 * question holds it for a moment. It stops [LINGER_MS] after the last hold, so a follow-up question
 * finds it warm, and the camera (which the phone powers) isn't left running.
 */
class RealSense(context: Context) {

    /** The camera, as librealsense reports it. */
    data class Camera(val name: String, val serial: String, val usb: String, val firmware: String)

    sealed interface State {
        /** No RealSense is plugged in. */
        data object Absent : State
        /** Android only opens a USB camera for an app with the camera permission; Sago's own screen asks for it. */
        data object NeedsCameraPermission : State
        /** Android's "Allow Sago to access…" dialog is up, or was declined. */
        data object NeedsUsbPermission : State
        data object Opening : State
        /** Opened; [streaming] while pictures are coming. */
        data class Ready(val camera: Camera, val streaming: Boolean) : State
        data class Failed(val why: String) : State
    }

    /** Live numbers for the feed screen. */
    data class Stats(val fps: Float, val centreMetres: Float, val frames: Long, val flowing: Boolean, val depthCoverage: Float)

    /**
     * One colour picture with the depth camera's distances lined up to it, on a 3x3 grid from the top left:
     * the median of each part, and its nearest real surface (10th percentile). Metres; 0 where nothing was measured.
     */
    class Still(val picture: Bitmap, val medians: FloatArray, val nearest: FloatArray)

    sealed interface Shot {
        class Taken(val still: Still) : Shot
        data object Absent : Shot
        data object NeedsCameraPermission : Shot
        data object NeedsUsbPermission : Shot
        data class Failed(val why: String) : Shot
    }

    private val app = context.applicationContext
    private val usb = app.getSystemService(UsbManager::class.java)
    // One thread for everything that touches the camera, so opening, starting and stopping never overlap.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + io)

    private val _state = MutableStateFlow<State>(State.Absent)
    val state: StateFlow<State> = _state.asStateFlow()

    /** A RealSense is plugged in, whether or not Sago may use it yet. */
    val plugged: Boolean get() = state.value != State.Absent

    private var device: UsbDevice? = null
    private var connection: UsbDeviceConnection? = null
    private var camera: Camera? = null
    private var holds = 0
    private var lingering: Job? = null
    private var streaming = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val d = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (d != null && isRealSense(d)) {
                    Log.i(TAG, "Attached: ${d.productName}")
                    refresh()
                }
                // Also before it was opened (waiting for permission, say): the state goes back to Absent.
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (d != null && isRealSense(d)) {
                    Log.i(TAG, "Detached: ${d.productName}")
                    scope.launch {
                        if (d.deviceName == device?.deviceName) close()
                        open(ask = false)
                    }
                }
                ACTION_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    Log.i(TAG, "USB permission ${if (granted) "granted" else "declined"}")
                    if (granted) refresh() else _state.value = State.NeedsUsbPermission
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_PERMISSION)
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        refresh()
    }

    /** Looks for the camera and opens it, asking Android for permission when [ask] (it shows a dialog). */
    fun refresh(ask: Boolean = false) {
        scope.launch { open(ask) }
    }

    /** After a failure: closes the camera and opens it again, streaming if something holds it. */
    fun retry() {
        scope.launch {
            close()
            open(ask = true)
        }
    }

    private suspend fun open(ask: Boolean) {
        val found = usb.deviceList.values.firstOrNull(::isRealSense)
        if (found == null) {
            if (connection != null) close()
            _state.value = State.Absent
            return
        }
        if (connection != null && found.deviceName == device?.deviceName) return
        if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            _state.value = State.NeedsCameraPermission
            return
        }
        if (!usb.hasPermission(found)) {
            _state.value = State.NeedsUsbPermission
            if (ask) {
                val intent = Intent(ACTION_PERMISSION).setPackage(app.packageName)
                // Mutable: Android adds the device and the answer to it.
                val pending = PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_MUTABLE)
                usb.requestPermission(found, pending)
            }
            return
        }
        _state.value = State.Opening
        val conn = usb.openDevice(found)
        if (conn == null) {
            _state.value = State.Failed("Android didn't open the camera")
            return
        }
        val about = runCatching { Native.addDevice(found.deviceName, conn.fileDescriptor) }.getOrElse { "" }
        if (about.isEmpty()) {
            conn.close()
            _state.value = State.Failed("librealsense didn't find a camera on ${found.productName}")
            return
        }
        val parts = about.split('|')
        device = found
        connection = conn
        camera = Camera(parts[0], parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" }, parts.getOrElse(3) { "" })
        Log.i(TAG, "Opened $camera")
        _state.value = State.Ready(camera!!, streaming = false)
        if (holds > 0) start()
    }

    private fun close() {
        lingering?.cancel()
        if (streaming) Native.stop()
        streaming = false
        connection?.let {
            Native.removeDevice(it.fileDescriptor)
            it.close()
        }
        connection = null
        device = null
        camera = null
        _state.value = State.Absent
    }

    private fun start() {
        if (streaming || connection == null) return
        val why = Native.start(COLOR_WIDTH, COLOR_HEIGHT, DEPTH_WIDTH, DEPTH_HEIGHT, FPS)
        streaming = why.isEmpty()
        camera?.let { _state.value = if (streaming) State.Ready(it, streaming = true) else State.Failed("The camera didn't start: $why") }
    }

    private fun stop() {
        if (!streaming) return
        Native.stop()
        streaming = false
        camera?.let { _state.value = State.Ready(it, streaming = false) }
    }

    /** Keeps the pictures coming until the returned handle is closed (the feed screen, while it is on screen). */
    fun hold(): AutoCloseable {
        scope.launch {
            holds++
            lingering?.cancel()
            start()
        }
        var closed = false
        return AutoCloseable {
            if (closed) return@AutoCloseable
            closed = true
            scope.launch { release() }
        }
    }

    private fun release() {
        holds--
        if (holds > 0) return
        lingering?.cancel()
        lingering = scope.launch {
            delay(LINGER_MS)
            if (holds == 0) stop()
        }
    }

    /**
     * Draws the colour pictures (or the coloured depth map, for [depth]) into [surface] until the
     * returned handle is closed; close it before releasing the surface. Any number of views may show.
     */
    fun show(surface: Surface, depth: Boolean): AutoCloseable {
        val id = Native.addSurface(surface, depth)
        return AutoCloseable { if (id != 0) Native.removeSurface(id) }
    }

    fun stats(): Stats {
        val s = FloatArray(5)
        Native.stats(s)
        return Stats(s[0], s[1], s[2].toLong(), s[3] > 0f, s[4])
    }

    /** Metres at ([x], [y]), each 0-1 across the depth picture; 0 where nothing was measured. */
    fun distanceAt(x: Float, y: Float): Float = Native.distanceAt(x, y)

    /**
     * A still for a question: starts the camera if needed and waits for its exposure to settle, about
     * [SETTLE_FRAMES] frames, or takes the newest frame when it was already running.
     */
    suspend fun still(): Shot = withContext(io) {
        open(ask = true)
        when (val s = _state.value) {
            State.Absent -> return@withContext Shot.Absent
            State.NeedsCameraPermission -> return@withContext Shot.NeedsCameraPermission
            State.NeedsUsbPermission -> return@withContext Shot.NeedsUsbPermission
            // Opened but it didn't start: try again rather than wait for someone to tap Try again.
            is State.Failed -> if (connection == null) return@withContext Shot.Failed(s.why)
            else -> Unit
        }
        holds++
        lingering?.cancel()
        try {
            // Pictures counted from here: one new frame when it is running and settled, else enough for the
            // exposure to settle; never a frame from before the question (a stall's last picture, say).
            val before = stats()
            val warm = streaming && before.flowing && before.frames >= SETTLE_FRAMES
            val need = when {
                warm -> before.frames + 1
                streaming -> before.frames + SETTLE_FRAMES
                else -> SETTLE_FRAMES
            }
            start()
            if (!streaming) return@withContext Shot.Failed((state.value as? State.Failed)?.why ?: "the camera didn't start")
            val t0 = System.nanoTime()
            val ready = withTimeoutOrNull(START_TIMEOUT_MS) {
                while (stats().frames < need) delay(30)
                true
            } ?: false
            if (!ready) return@withContext Shot.Failed("no pictures came from the camera")
            val buffer = ByteBuffer.allocateDirect(MAX_COLOR_BYTES)
            val distances = FloatArray(18)
            val size = Native.snapshot(buffer, distances) ?: return@withContext Shot.Failed("no picture was ready")
            val bitmap = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888)
            buffer.rewind()
            bitmap.copyPixelsFromBuffer(buffer)
            Log.i(TAG, "Still ${size[0]}x${size[1]} after ${(System.nanoTime() - t0) / 1_000_000} ms (${if (warm) "warm" else "cold start"}), " +
                "medians ${distances.take(9).joinToString { "%.2f".format(it) }}, nearest ${distances.drop(9).joinToString { "%.2f".format(it) }}")
            Shot.Taken(Still(bitmap, distances.copyOfRange(0, 9), distances.copyOfRange(9, 18)))
        } finally {
            release()
        }
    }

    private fun isRealSense(d: UsbDevice) = d.vendorId == INTEL_VENDOR_ID

    companion object {
        private const val TAG = "SagoRealSense"
        private const val ACTION_PERMISSION = "dev.sago.realsense.USB_PERMISSION"
        private const val INTEL_VENDOR_ID = 0x8086
        // The D455 at the sizes Hearsight ran on this phone: 30 frames a second fits a USB 3 link.
        const val COLOR_WIDTH = 640
        const val COLOR_HEIGHT = 480
        const val DEPTH_WIDTH = 640
        const val DEPTH_HEIGHT = 480
        private const val FPS = 30
        private const val MAX_COLOR_BYTES = COLOR_WIDTH * COLOR_HEIGHT * 4
        /** About half a second at 30 frames a second: the exposure settles from a cold start. */
        private const val SETTLE_FRAMES = 15L
        private const val START_TIMEOUT_MS = 6_000L
        private const val LINGER_MS = 20_000L
    }
}
