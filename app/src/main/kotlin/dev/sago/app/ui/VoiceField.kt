package dev.sago.app.ui

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.lerp
import dev.sago.app.R
import dev.sago.app.graph
import dev.sago.app.ui.theme.SagoTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The instrument's field: the grille, or, while Sago uses the RealSense, the camera's live picture in its
 * place. The picture opens out of the grille's circle into a full-width 4:3 view inside a perforated
 * bezel, and closes back into the circle when the camera stops. The bezel's holes show the voice as the
 * grille's do: light climbing both sides from the bottom with the level while listening, waves rising
 * while speaking, a lit arc circling while thinking. Changes of state fade over [BLEND_MS].
 * Mockup: design/mockups/camera-viewfinder.html.
 */
@Composable
fun VoiceField(
    state: FieldState,
    label: String,
    level: (() -> Float)?,
    pitch: Dp,
    camera: Boolean,
    onOpenCamera: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 0 is the grille, 1 the camera's picture. Compose's animations follow the system animation scale.
    val open by animateFloatAsState(if (camera) 1f else 0f, tween(MORPH_MS, easing = FastOutSlowInEasing), label = "camera")
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val grille = grilleSize(pitch)
        val pictureWidth = maxWidth - (GUTTER + BEZEL) * 2
        val pictureHeight = pictureWidth * 3 / 4
        Box(Modifier.fillMaxWidth().height(lerp(grille, pictureHeight + BEZEL * 2, open)), contentAlignment = Alignment.Center) {
            if (open < 1f) {
                // The grille fades and swells a little as the picture opens out of it.
                Grille(
                    state,
                    Modifier.graphicsLayer {
                        alpha = (1f - open / 0.55f).coerceIn(0f, 1f)
                        scaleX = 1f + 0.1f * open
                        scaleY = 1f + 0.1f * open
                    },
                    level, label, pitch,
                )
            }
            if (open > 0f) Viewfinder(state, label, level, open, pictureWidth, pictureHeight, grille, onOpenCamera)
        }
    }
}

/** The camera's picture in its window, and the perforated bezel around it. */
@Composable
private fun Viewfinder(
    state: FieldState,
    label: String,
    level: (() -> Float)?,
    open: Float,
    pictureWidth: Dp,
    pictureHeight: Dp,
    grille: Dp,
    onOpen: () -> Unit,
) {
    val camera = LocalContext.current.graph.realSense
    val colors = SagoTheme.colors
    val motion = rememberBezelMotion(state, level)
    val description = "$label. ${stringResource(R.string.cd_camera_monitor)}"
    val window = WindowShape(open, grille)
    Box(Modifier.requiredSize(pictureWidth + BEZEL * 2, pictureHeight + BEZEL * 2), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .requiredSize(pictureWidth, pictureHeight)
                .graphicsLayer {
                    shape = window
                    clip = true
                    alpha = (open / 0.35f).coerceIn(0f, 1f)
                }
                // The grille plate shows until the camera's first picture comes, about a second from cold.
                .background(MaterialTheme.colorScheme.surfaceContainer),
        ) {
            CameraPicture(camera, depth = false, Modifier.fillMaxSize())
            // Over the TextureView, which would otherwise take the touch.
            Box(
                Modifier
                    .matchParentSize()
                    .semantics { contentDescription = description }
                    .clickable(onClickLabel = stringResource(R.string.cd_camera_monitor_open), role = Role.Button, onClick = onOpen),
            )
        }
        Canvas(Modifier.fillMaxSize()) {
            val shown = ((open - 0.5f) / 0.5f).coerceIn(0f, 1f)
            if (shown == 0f) return@Canvas
            val bezel = BEZEL.toPx()
            val rect = window.rect(Size(pictureWidth.toPx(), pictureHeight.toPx()), this)
            val holes = perimeter(
                center = center,
                width = rect.width + bezel,
                height = rect.height + bezel,
                radius = rect.topLeftCornerRadius.x + bezel / 2,
                count = holeCount(pictureWidth.toPx(), pictureHeight.toPx(), bezel, CORNER.toPx(), HOLE_STEP.toPx()),
            )
            val t = motion.seconds
            for (h in holes) {
                val v = lerp(
                    bezelIntensity(motion.previous, h.fromBottom, h.around, t, motion.level),
                    bezelIntensity(motion.current, h.fromBottom, h.around, t, motion.level),
                    motion.blend,
                ).coerceIn(0f, 1f)
                val color = if (v > 0.04f) lerp(colors.hole, colors.holeLit, 0.35f + 0.65f * v) else colors.hole
                drawCircle(color, radius = HOLE.toPx() + v * GROW.toPx(), center = Offset(h.x, h.y), alpha = shown)
            }
        }
    }
}

/**
 * The picture's window as it opens: a circle a little inside the grille's size at 0, the picture's
 * 4:3 rectangle with 12 dp corners at 1, centred.
 */
private class WindowShape(private val open: Float, private val grille: Dp) : Shape {
    fun rect(size: Size, density: Density): RoundRect = with(density) {
        val start = grille.toPx() * 0.92f
        val w = androidx.compose.ui.util.lerp(start, size.width, open)
        val h = androidx.compose.ui.util.lerp(start, size.height, open)
        val r = androidx.compose.ui.util.lerp(start / 2, CORNER.toPx(), open).coerceAtMost(min(w, h) / 2)
        val left = (size.width - w) / 2
        val top = (size.height - h) / 2
        RoundRect(left, top, left + w, top + h, CornerRadius(r))
    }

    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density) = Outline.Rounded(rect(size, density))
}

/** The bezel's moving parts: seconds, the smoothed voice level, and the fade from the last state to this one. */
private class BezelMotion {
    var seconds by mutableFloatStateOf(STATIC_T)
    var level by mutableFloatStateOf(0f)
    var current by mutableStateOf(FieldState.IDLE)
    var previous by mutableStateOf(FieldState.IDLE)
    var blend by mutableFloatStateOf(1f)
}

@Composable
private fun rememberBezelMotion(state: FieldState, level: (() -> Float)?): BezelMotion {
    val context = LocalContext.current
    val animate = remember { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f }
    val motion = remember { BezelMotion().apply { current = state; previous = state } }
    val currentLevel by rememberUpdatedState(level)
    val blend = remember { Animatable(1f) }
    LaunchedEffect(state) {
        if (state == motion.current) return@LaunchedEffect
        motion.previous = motion.current
        motion.current = state
        blend.snapTo(0f)
        blend.animateTo(1f, tween(BLEND_MS)) { motion.blend = value }
    }
    LaunchedEffect(animate) {
        if (!animate) return@LaunchedEffect
        val start = withFrameNanos { it }
        while (true) withFrameNanos { now ->
            val t = (now - start) / 1e9f
            motion.seconds = t
            // The level rises fast and falls slowly, so the light doesn't flicker with every syllable.
            val raw = when (motion.current) {
                FieldState.LISTENING -> currentLevel?.invoke() ?: standInVoice(t)
                FieldState.SPEAKING -> currentLevel?.invoke() ?: standInSpeech(t)
                else -> 0f
            }
            motion.level += (raw - motion.level) * if (raw > motion.level) 0.45f else 0.12f
        }
    }
    return motion
}

/** A hole on the bezel: where it is, how far from the bottom centre (0) to the top (1), and how far round, clockwise (0-1). */
private class BezelHole(val x: Float, val y: Float, val fromBottom: Float, val around: Float)

/**
 * How lit a bezel hole is, 0-1. Listening: the light climbs both sides from the bottom as high as the
 * level. Speaking: waves rise from the bottom with the speech. Thinking or searching: two lit arcs
 * circle the picture. Loading: one, slower.
 */
private fun bezelIntensity(state: FieldState, fromBottom: Float, around: Float, t: Float, level: Float): Float = when (state) {
    FieldState.IDLE, FieldState.MISSING -> 0f
    FieldState.LISTENING -> {
        val edge = level * 1.05f
        if (fromBottom <= edge) 1f - fromBottom * 0.35f else max(0f, 1f - (fromBottom - edge) * 7f)
    }
    FieldState.SPEAKING -> max(0f, level * (1f - fromBottom * 0.55f) - 0.12f + 0.32f * cos(fromBottom * 13f - t * 8f))
    FieldState.THINKING, FieldState.ONLINE -> max(comet(around, t * 0.42f), comet(around, t * 0.42f + 0.5f)) * 0.9f
    FieldState.LOADING -> comet(around, t * 0.25f) * 0.7f
}

/** A lit arc whose head is at [head] (0-1 round the loop), fading over the 16% behind it. */
private fun comet(around: Float, head: Float): Float {
    val back = (((head - around) % 1f) + 1f) % 1f
    return if (back < 0.16f) 1f - back / 0.16f else 0f
}

/** How many holes go round the bezel, from its full size: one every [step]. */
private fun holeCount(pictureWidth: Float, pictureHeight: Float, bezel: Float, corner: Float, step: Float): Int {
    val w = pictureWidth + bezel
    val h = pictureHeight + bezel
    val r = corner + bezel / 2
    return ((2 * (w + h) - (8 - 2 * PI.toFloat()) * r) / step).roundToInt()
}

/** [count] holes spaced evenly round a rounded rectangle, starting at the bottom centre and going clockwise. */
private fun perimeter(center: Offset, width: Float, height: Float, radius: Float, count: Int): List<BezelHole> {
    val r = min(radius, min(width, height) / 2)
    val across = width - 2 * r
    val down = height - 2 * r
    val arc = PI.toFloat() * r / 2
    val total = 2 * across + 2 * down + 4 * arc
    val (cx, cy) = center
    val left = cx - width / 2
    val right = cx + width / 2
    val top = cy - height / 2
    val bottom = cy + height / 2
    fun corner(x: Float, y: Float, from: Float, u: Float): Pair<Float, Float> {
        val a = from + u / r
        return (x + cos(a) * r) to (y + sin(a) * r)
    }
    val segments: List<Pair<Float, (Float) -> Pair<Float, Float>>> = listOf(
        across / 2 to { u -> (cx - u) to bottom },
        arc to { u -> corner(left + r, bottom - r, PI.toFloat() / 2, u) },
        down to { u -> left to (bottom - r - u) },
        arc to { u -> corner(left + r, top + r, PI.toFloat(), u) },
        across to { u -> (left + r + u) to top },
        arc to { u -> corner(right - r, top + r, 1.5f * PI.toFloat(), u) },
        down to { u -> right to (top + r + u) },
        arc to { u -> corner(right - r, bottom - r, 0f, u) },
        across / 2 to { u -> (right - r - u) to bottom },
    )
    return List(count) { i ->
        val around = (i + 0.5f) / count
        var s = around * total
        var point = cx to bottom
        for ((length, at) in segments) {
            if (s <= length) {
                point = at(s)
                break
            }
            s -= length
        }
        BezelHole(point.first, point.second, min(around, 1f - around) * 2f, around)
    }
}

private const val MORPH_MS = 520
private const val BLEND_MS = 350
private const val STATIC_T = 0.3f
private val GUTTER = 20.dp
private val BEZEL = 14.dp
private val CORNER = 12.dp
private val HOLE_STEP = 9.5.dp
private val HOLE = 1.9.dp
private val GROW = 1.7.dp
