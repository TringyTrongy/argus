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
 * A small live colour picture, 4:3, [width] wide: at the end of the grille band while the person types
 * or reads (the full field shows it in the grille's place, [VoiceField]). Tapping it opens the
 * RealSense screen.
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

/** The smallest camera picture: 48 dp tall at 4:3, the least a touch target may be. */
val MIN_MONITOR = 64.dp
