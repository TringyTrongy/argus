package dev.sago.app.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * One still from the back camera, with nothing shown on screen, for "what's in front of me". The
 * camera gets a moment on small frames first, as a camera app's viewfinder gives it, so exposure and
 * focus have settled; the picture is turned the way the phone was held.
 */
class CameraShot(private val context: Context) {

    sealed interface Result {
        data class Photo(val bitmap: Bitmap) : Result
        data object NoPermission : Result
        data class Failed(val why: String) : Result
    }

    /** [torch]: the flashlight on while the picture is taken, for a scene too dark to see. */
    suspend fun take(torch: Boolean = false): Result {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return Result.NoPermission
        val t0 = System.nanoTime()
        val manager = context.getSystemService(CameraManager::class.java)
        val id = runCatching {
            manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        }.getOrNull() ?: return Result.Failed("no back camera")
        val chars = manager.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return Result.Failed("no stream sizes")
        val still = pick(map.getOutputSizes(ImageFormat.JPEG), STILL_WIDTH) ?: return Result.Failed("no JPEG size")
        val small = pick(map.getOutputSizes(ImageFormat.YUV_420_888), FINDER_WIDTH) ?: return Result.Failed("no YUV size")
        val held = heldDegrees()
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val thread = HandlerThread("sago-camera").apply { start() }
        val handler = Handler(thread.looper)
        val executor = Executor { handler.post(it) }
        val finder = ImageReader.newInstance(small.width, small.height, ImageFormat.YUV_420_888, 2)
        val jpeg = ImageReader.newInstance(still.width, still.height, ImageFormat.JPEG, 1)
        finder.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, handler)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        try {
            device = open(manager, id, handler) ?: return Result.Failed(lastError ?: "the camera didn't open")
            session = configure(device, listOf(finder, jpeg), executor) ?: return Result.Failed("the camera session failed")

            // The viewfinder: let auto-exposure and focus settle before the picture.
            val settled = CompletableDeferred<Unit>()
            val viewfinder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(finder.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (torch) set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            }.build()
            val start = System.nanoTime()
            session.setRepeatingRequest(viewfinder, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                    val af = result.get(CaptureResult.CONTROL_AF_STATE)
                    val aeDone = ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED || ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                    val afDone = af == null || af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        af == CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED || af == CaptureResult.CONTROL_AF_STATE_INACTIVE
                    if (aeDone && afDone && System.nanoTime() - start > MIN_FINDER_MS * 1_000_000) settled.complete(Unit)
                }
            }, handler)
            withTimeoutOrNull(MAX_FINDER_MS) { settled.await() }
            val settleMs = (System.nanoTime() - start) / 1_000_000

            val picture = CompletableDeferred<ByteArray?>()
            jpeg.setOnImageAvailableListener({ r ->
                r.acquireLatestImage()?.use { img ->
                    val buf = img.planes[0].buffer
                    picture.complete(ByteArray(buf.remaining()).also { buf.get(it) })
                }
            }, handler)
            val shot = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jpeg.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.JPEG_ORIENTATION, (sensor + held) % 360)
                set(CaptureRequest.JPEG_QUALITY, 90.toByte())
                if (torch) set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            }.build()
            session.capture(shot, null, handler)
            val bytes = withTimeoutOrNull(STILL_TIMEOUT_MS) { picture.await() } ?: return Result.Failed("no picture came")
            val bitmap = decode(bytes) ?: return Result.Failed("the picture couldn't be read")
            Log.i(TAG, "Camera: ${still.width}x${still.height} -> ${bitmap.width}x${bitmap.height}, held at $held°, torch $torch, brightness ${brightness(bitmap)}, settled in $settleMs ms, ${(System.nanoTime() - t0) / 1_000_000} ms in all")
            return Result.Photo(bitmap)
        } catch (t: Throwable) {
            Log.w(TAG, "Camera failed", t)
            return Result.Failed(t.message ?: t::class.java.simpleName)
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            finder.close()
            jpeg.close()
            thread.quitSafely()
        }
    }

    @Volatile private var lastError: String? = null

    private suspend fun open(manager: CameraManager, id: String, handler: Handler): CameraDevice? = withTimeoutOrNull(OPEN_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            try {
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (cont.isActive) cont.resume(camera) else camera.close()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        lastError = "the camera was taken by another app"
                        camera.close()
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        lastError = when (error) {
                            ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> "the camera is in use"
                            ERROR_CAMERA_DISABLED -> "the camera is disabled (Sago isn't on screen, or a policy blocks it)"
                            else -> "camera error $error"
                        }
                        camera.close()
                        if (cont.isActive) cont.resume(null)
                    }
                }, handler)
            } catch (e: Exception) {
                lastError = e.message
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private suspend fun configure(device: CameraDevice, readers: List<ImageReader>, executor: Executor): CameraCaptureSession? = withTimeoutOrNull(OPEN_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            device.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    readers.map { OutputConfiguration(it.surface) },
                    executor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (cont.isActive) cont.resume(s)
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            if (cont.isActive) cont.resume(null)
                        }
                    },
                ),
            )
        }
    }

    /**
     * How the phone is held, as the camera counts it: 0 upright, 90 with its left side up, 180 upside
     * down, 270 with its right side up. From one reading of gravity; upright if there is none.
     */
    private suspend fun heldDegrees(): Int {
        val sensors = context.getSystemService(SensorManager::class.java)
        val gravity = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return 0
        val reading = withTimeoutOrNull(SENSOR_TIMEOUT_MS) {
            suspendCancellableCoroutine<Pair<Float, Float>> { cont ->
                val listener = object : SensorEventListener {
                    override fun onSensorChanged(e: SensorEvent) {
                        sensors.unregisterListener(this)
                        if (cont.isActive) cont.resume(e.values[0] to e.values[1])
                    }

                    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit
                }
                sensors.registerListener(listener, gravity, SensorManager.SENSOR_DELAY_UI)
                cont.invokeOnCancellation { sensors.unregisterListener(listener) }
            }
        } ?: return 0
        val (x, y) = reading
        return when {
            abs(y) >= abs(x) -> if (y >= 0) 0 else 180
            x < 0 -> 90
            else -> 270
        }
    }

    /** The size closest to [width] wide, preferring 4:3, the sensor's own shape. */
    private fun pick(sizes: Array<Size>?, width: Int): Size? {
        val all = sizes?.toList().orEmpty().ifEmpty { return null }
        val fourThree = all.filter { abs(it.width * 3 - it.height * 4) <= it.width / 50 }.ifEmpty { all }
        return fourThree.minByOrNull { abs(it.width - width) }
    }

    companion object {
        private const val TAG = "Sago"
        /**
         * Below this average brightness (0 to 255) a picture shows next to nothing. On the phone, lying on its back
         * on a desk: 37, and 107 with the torch on.
         */
        const val DARK = 45

        /** The JPEG, turned upright if the camera only noted the turn in its EXIF, and no bigger than needed. */
        fun decode(bytes: ByteArray): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= DECODE_EDGE) sample *= 2
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val degrees = runCatching {
                when (ExifInterface(bytes.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            }.getOrDefault(0)
            if (degrees == 0) return bitmap
            return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)
                .also { if (it !== bitmap) bitmap.recycle() }
        }

        /** The picture's average brightness, 0 to 255, from a 32 by 32 thumbnail. */
        fun brightness(bitmap: Bitmap): Int {
            val small = Bitmap.createScaledBitmap(bitmap, 32, 32, true)
            var sum = 0L
            for (y in 0 until 32) for (x in 0 until 32) {
                val c = small.getPixel(x, y)
                sum += (299 * ((c shr 16) and 0xFF) + 587 * ((c shr 8) and 0xFF) + 114 * (c and 0xFF)) / 1000
            }
            if (small !== bitmap) small.recycle()
            return (sum / 1024).toInt()
        }
        /** Plenty for the vision model, which sees the picture at about 1,024 px across. */
        private const val STILL_WIDTH = 2048
        private const val FINDER_WIDTH = 640
        private const val DECODE_EDGE = 1024
        private const val MIN_FINDER_MS = 300L
        private const val MAX_FINDER_MS = 1500L
        private const val OPEN_TIMEOUT_MS = 3000L
        private const val STILL_TIMEOUT_MS = 3000L
        private const val SENSOR_TIMEOUT_MS = 300L
    }
}
