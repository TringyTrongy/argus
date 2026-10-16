package dev.sago.realsense

import android.view.Surface
import java.nio.ByteBuffer

/** libsago_realsense (src/main/cpp/realsense.cpp): librealsense 2.50 over Android's USB file descriptor. */
internal object Native {
    init {
        System.loadLibrary("sago_realsense")
    }

    /** Hands librealsense the camera Android opened: "name|serial|USB|firmware", or "" if none came of it. */
    external fun addDevice(path: String, fd: Int): String

    external fun removeDevice(fd: Int)

    /** Colour (RGBA) and depth streaming: "" when they run, else why not. Falls back to 15 frames a second. */
    external fun start(colorWidth: Int, colorHeight: Int, depthWidth: Int, depthHeight: Int, fps: Int): String

    /** Stops streaming; waits up to a fifth of a second for the stream thread. */
    external fun stop()

    /** Starts drawing the colour (or [depth]) pictures into [surface]: the view's id, 0 if it can't. */
    external fun addSurface(surface: Surface, depth: Boolean): Int

    /** Stops drawing into a view; after this returns, its surface may be released. */
    external fun removeSurface(id: Int)

    /** [frames a second, metres at the middle of the depth image, frames since start, 1 while frames come, depth coverage]. */
    external fun stats(out: FloatArray)

    /** Metres at ([x], [y]), each 0-1 across the depth image; 0 where nothing was measured. */
    external fun distanceAt(x: Float, y: Float): Float

    /**
     * The newest colour picture into [rgba] (direct, width x height x 4) and, with depth lined up to it, a 3x3
     * grid into [distances]: nine medians then nine near distances, row by row from the top left, metres.
     * Returns [width, height], or null without a picture.
     */
    external fun snapshot(rgba: ByteBuffer, distances: FloatArray): IntArray?
}
