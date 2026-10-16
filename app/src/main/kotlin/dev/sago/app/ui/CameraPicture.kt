package dev.sago.app.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.sago.app.R
import dev.sago.app.graph
import dev.sago.realsense.RealSense

/**
 * A TextureView the RealSense draws into: its colour pictures, or the coloured depth map for [depth].
 * It shows nothing unless the camera is streaming for someone (the feed screen, or a question).
 */
@Composable
fun CameraPicture(camera: RealSense, depth: Boolean, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var surface: Surface? = null
                    private var shown: AutoCloseable? = null

                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                        texture.setDefaultBufferSize(RealSense.COLOR_WIDTH, RealSense.COLOR_HEIGHT)
                        surface = Surface(texture).also { shown = camera.show(it, depth) }
                    }

                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        // The camera stops drawing before the surface goes.
                        shown?.close()
                        shown = null
                        surface?.release()
                        surface = null
                        return true
                    }

                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                }
            }
        },
        modifier = modifier,
    )
}

/**
 * The small live colour picture beside the grille while Sago uses the camera, so whoever is with the
 * person can see what it sees; tapping it opens the RealSense screen. [width] is what fits beside the
 * grille without covering a hole ([monitorWidth]); the picture is 4:3. Mockup: design/mockups/camera-in-use.html.
 */
@Composable
fun CameraMonitor(onOpen: () -> Unit, width: Dp, modifier: Modifier = Modifier) {
    val camera = LocalContext.current.graph.realSense
    val description = stringResource(R.string.cd_camera_monitor)
    Box(
        modifier
            .size(width, width * 3 / 4)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer),
    ) {
        CameraPicture(camera, depth = false, Modifier.fillMaxSize())
        // On top of the TextureView, which would otherwise get the touch.
        Box(
            Modifier
                .matchParentSize()
                .semantics { contentDescription = description }
                .clickable(onClickLabel = stringResource(R.string.cd_camera_monitor_open), role = Role.Button, onClick = onOpen),
        )
    }
}

/**
 * How wide the camera picture can be beside a grille of [grille] width in a row [available] wide: the
 * space at one side, less 12 dp to the edge and 6 dp to the grille, at most 104 dp. On the OnePlus 15
 * at its display size (363 dp wide) beside the 172 dp grille, about 77 dp. Null when under 64 dp (a
 * row under about 336 dp, at a larger display size): smaller, it would be under 48 dp tall to tap, and
 * a fixed size would cover holes.
 */
fun monitorWidth(available: Dp, grille: Dp): Dp? = ((available - grille) / 2 - 18.dp).let { if (it < MIN_MONITOR) null else it.coerceAtMost(104.dp) }

/** The smallest camera picture: 48 dp tall at 4:3, the least a touch target may be. */
val MIN_MONITOR = 64.dp
