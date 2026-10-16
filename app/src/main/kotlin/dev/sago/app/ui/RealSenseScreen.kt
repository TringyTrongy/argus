package dev.sago.app.ui

import android.Manifest
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Usb
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sago.app.R
import dev.sago.app.graph
import dev.sago.app.ui.theme.SagoTheme
import dev.sago.realsense.RealSense
import kotlinx.coroutines.delay

/**
 * The RealSense camera's two pictures, colour above depth, so the person (or whoever helps them) can
 * aim it and see that it works, with the distance at a mark on the depth picture. Streaming runs
 * while this screen is in view; Sago's questions use the same camera on their own.
 * Mockup: design/mockups/realsense.html.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RealSenseScreen(onBack: () -> Unit) {
    val camera = LocalContext.current.graph.realSense
    val state by camera.state.collectAsStateWithLifecycle()
    // Pictures only while the screen is in view: leaving it, or the phone locking, lets the camera stop.
    LifecycleStartEffect(camera) {
        val hold = camera.hold()
        onStopOrDispose { hold.close() }
    }
    // Opening the screen is the moment to ask Android for the camera, if it hasn't been allowed yet.
    LaunchedEffect(camera) { camera.refresh(ask = true) }

    var stats by remember { mutableStateOf<RealSense.Stats?>(null) }
    // Where distance is read on the depth picture, 0-1 each way; the middle until tapped.
    var markX by rememberSaveable { mutableFloatStateOf(0.5f) }
    var markY by rememberSaveable { mutableFloatStateOf(0.5f) }
    var reading by remember { mutableFloatStateOf(0f) }
    val streaming = (state as? RealSense.State.Ready)?.streaming == true
    LaunchedEffect(streaming) {
        while (streaming) {
            stats = camera.stats()
            reading = camera.distanceAt(markX, markY)
            delay(STATS_EVERY_MS)
        }
        stats = null
    }

    val marking = when (val s = state) {
        RealSense.State.Absent -> stringResource(R.string.rs_mark_absent)
        RealSense.State.NeedsCameraPermission, RealSense.State.NeedsUsbPermission -> stringResource(R.string.rs_mark_permission)
        RealSense.State.Opening -> stringResource(R.string.rs_mark_opening)
        is RealSense.State.Failed -> stringResource(R.string.rs_mark_failed)
        is RealSense.State.Ready -> when {
            !s.streaming -> stringResource(R.string.rs_mark_starting)
            stats?.let { it.frames > 0 && !it.flowing } == true -> stringResource(R.string.rs_mark_stalled)
            (stats?.fps ?: 0f) > 0f -> stringResource(R.string.rs_mark_fps, stats!!.fps.toInt())
            else -> stringResource(R.string.rs_mark_starting)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.rs_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.cd_back)) }
                },
                actions = {
                    Text(
                        marking,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 16.dp),
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad).padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp)) {
            when (val s = state) {
                is RealSense.State.Ready -> Feeds(
                    camera = camera,
                    about = s.camera,
                    reading = if (streaming) reading else 0f,
                    markX = markX,
                    markY = markY,
                    onMark = { x, y ->
                        markX = x
                        markY = y
                        reading = camera.distanceAt(x, y)
                    },
                )
                RealSense.State.Absent -> Empty(Icons.Outlined.Usb, stringResource(R.string.rs_absent_title), stringResource(R.string.rs_absent_body))
                RealSense.State.NeedsCameraPermission -> {
                    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                        if (granted) camera.refresh(ask = true)
                    }
                    Empty(
                        Icons.Outlined.Videocam, stringResource(R.string.rs_camera_permission_title), stringResource(R.string.rs_camera_permission_body),
                        action = stringResource(R.string.rs_allow) to { ask.launch(Manifest.permission.CAMERA) },
                    )
                }
                RealSense.State.NeedsUsbPermission -> Empty(
                    Icons.Outlined.Videocam, stringResource(R.string.rs_usb_permission_title), stringResource(R.string.rs_usb_permission_body),
                    action = stringResource(R.string.rs_allow) to { camera.refresh(ask = true) },
                )
                RealSense.State.Opening -> Empty(Icons.Outlined.Videocam, stringResource(R.string.rs_opening), null)
                is RealSense.State.Failed -> Empty(
                    Icons.Outlined.ErrorOutline, stringResource(R.string.rs_failed_title), s.why,
                    action = stringResource(R.string.rs_try_again) to { camera.retry() },
                )
            }
        }
    }
}

/** Colour above depth (side by side when the phone is on its side), the reading, and what the camera is. */
@Composable
private fun Feeds(
    camera: RealSense,
    about: RealSense.Camera,
    reading: Float,
    markX: Float,
    markY: Float,
    onMark: (Float, Float) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth > maxHeight
        val color: @Composable (Modifier) -> Unit = { m ->
            Pane(stringResource(R.string.rs_colour), null, m) { Picture(camera::setColorSurface) }
        }
        val depthReading = if (reading > 0f) stringResource(R.string.rs_reading, metres(reading)) else stringResource(R.string.rs_reading_none)
        val depth: @Composable (Modifier) -> Unit = { m ->
            Pane(stringResource(R.string.rs_depth), depthReading, m) {
                Picture(camera::setDepthSurface)
                Mark(markX, markY, depthReading, onMark)
            }
        }
        val details = listOf(about.name, about.usb.takeIf { it.isNotBlank() }?.let { "USB $it" }, about.firmware.takeIf { it.isNotBlank() }?.let { "firmware $it" })
            .filterNotNull().filter { it.isNotBlank() }.joinToString(" · ")
        if (wide) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    color(Modifier.weight(1f))
                    depth(Modifier.weight(1f))
                }
                Footer(details)
            }
        } else {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                color(Modifier.fillMaxWidth())
                depth(Modifier.fillMaxWidth())
                Footer(details)
            }
        }
    }
}

@Composable
private fun Footer(details: String) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.rs_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Text(
            details,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

/** A picture with its marking above: 4:3 on the grille plate, 12 dp corners. */
@Composable
private fun Pane(label: String, reading: String?, modifier: Modifier, content: @Composable () -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.Bottom) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            if (reading != null) Text(reading, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
        }
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(4f / 3f)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer),
        ) { content() }
    }
}

/** A TextureView the camera draws into; it hands its surface over while it exists. */
@Composable
private fun Picture(attach: (Surface?) -> Unit) {
    AndroidView(
        factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var surface: Surface? = null

                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                        texture.setDefaultBufferSize(RealSense.COLOR_WIDTH, RealSense.COLOR_HEIGHT)
                        surface = Surface(texture).also(attach)
                    }

                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        attach(null)
                        surface?.release()
                        surface = null
                        return true
                    }

                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                }
            }
        },
        modifier = Modifier.fillMaxSize(),
    )
}

/** The ring where the distance is read; tapping the picture moves it there. */
@Composable
private fun Mark(x: Float, y: Float, reading: String, onMark: (Float, Float) -> Unit) {
    val ring = SagoTheme.colors.markOnPicture
    val rim = SagoTheme.colors.markRim
    Canvas(
        Modifier
            .fillMaxSize()
            .semantics { contentDescription = reading }
            .pointerInput(Unit) {
                detectTapGestures { p -> onMark((p.x / size.width).coerceIn(0f, 1f), (p.y / size.height).coerceIn(0f, 1f)) }
            },
    ) {
        val c = Offset(x * size.width, y * size.height)
        val r = 13.dp.toPx()
        drawCircle(rim, r + 1.75.dp.toPx(), c, style = Stroke(1.5.dp.toPx()))
        drawCircle(ring, r, c, style = Stroke(2.dp.toPx()))
        drawCircle(rim, r - 1.75.dp.toPx(), c, style = Stroke(1.5.dp.toPx()))
        drawCircle(rim, 3.dp.toPx(), c)
        drawCircle(ring, 2.dp.toPx(), c)
    }
}

/** Nothing to show yet: what is wrong, and the one thing to do about it. */
@Composable
private fun Empty(icon: ImageVector, title: String, body: String?, action: Pair<String, () -> Unit>? = null) {
    Column(
        Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(40.dp))
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        if (body != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 300.dp),
            )
        }
        if (action != null) {
            Spacer(Modifier.height(20.dp))
            FilledTonalButton(onClick = action.second) { Text(action.first) }
        }
    }
}

/** "0.62 m", "1.4 m": centimetres matter up close, less so farther away. */
private fun metres(m: Float) = if (m < 1f) "%.2f m".format(m) else "%.1f m".format(m)

private const val STATS_EVERY_MS = 250L
