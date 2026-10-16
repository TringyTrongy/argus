package dev.sago.app.ui

import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.sago.app.ui.theme.SagoTheme
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/** What the voice field shows. */
enum class FieldState { IDLE, LOADING, MISSING, LISTENING, THINKING, ONLINE, SPEAKING }

private const val RINGS = 9
private val PITCH = 14.dp
private val HOLE = 2.7.dp
private val GROW = 2.2.dp

private class Hole(val ring: Int, val angle: Float, val x: Float, val y: Float)

/** Holes in concentric rings, like the speaker of a Braun T3. Unit coordinates (ring pitch = 1). */
private val HOLES: List<Hole> = buildList {
    for (k in 0..RINGS) {
        val n = if (k == 0) 1 else (2 * PI * k * 14 / 13.5).roundToInt()
        for (i in 0 until n) {
            val a = (i.toFloat() / n) * 2 * PI.toFloat() - PI.toFloat() / 2
            val clockwise = ((a + PI.toFloat() / 2) + 2 * PI.toFloat()) % (2 * PI.toFloat())
            add(Hole(k, clockwise, cos(a) * k, sin(a) * k))
        }
    }
}

/**
 * The grille. [level] is the live microphone level (0..1) while listening and the speech envelope
 * while speaking; until the voice loop exists (Milestone 3) a gentle stand-in envelope is used.
 */
/** The grille's width and height at [pitch]: 268 dp at the full 14 dp pitch, 172 dp at 9 dp. */
fun grilleSize(pitch: Dp = PITCH): Dp = pitch * (RINGS * 2) + 16.dp * (pitch / PITCH)

@Composable
fun Grille(state: FieldState, modifier: Modifier = Modifier, level: (() -> Float)? = null, label: String, pitch: Dp = PITCH) {
    val colors = SagoTheme.colors
    val time = rememberFieldClock(state)
    val k = pitch / PITCH
    Canvas(modifier.size(grilleSize(pitch)).semantics { contentDescription = label }) {
        val pitchPx = pitch.toPx()
        val base = HOLE.toPx() * k
        val grow = GROW.toPx() * k
        val t = time()
        for (h in HOLES) {
            val v = intensity(state, h.ring, h.angle, t, level).coerceIn(0f, 1f)
            val color = if (v > 0.04f) lerp(colors.hole, colors.holeLit, 0.35f + 0.65f * v) else colors.hole
            drawCircle(color, radius = base + v * grow, center = center + Offset(h.x * pitchPx, h.y * pitchPx))
        }
    }
}

private const val BADGE_RINGS = 3
private val BADGE_PITCH = 6.dp
private val BADGE_HOLE = 1.5.dp
private val BADGE_GROW = 1.1.dp

/** The badge's holes: a centre and three rings, about 5.4 dp apart along each ring. */
private val BADGE_HOLES: List<Hole> = buildList {
    for (k in 0..BADGE_RINGS) {
        val n = if (k == 0) 1 else (2 * PI * k * 6 / 5.4).roundToInt()
        for (i in 0 until n) {
            val a = (i.toFloat() / n) * 2 * PI.toFloat() - PI.toFloat() / 2
            val clockwise = ((a + PI.toFloat() / 2) + 2 * PI.toFloat()) % (2 * PI.toFloat())
            add(Hole(k, clockwise, cos(a) * k, sin(a) * k))
        }
    }
}

/**
 * The grille in miniature, for command mode's puck: three rings that light as the full grille's do
 * (each stands for three of its nine).
 */
@Composable
fun GrilleBadge(state: FieldState, modifier: Modifier = Modifier, level: (() -> Float)? = null) {
    val colors = SagoTheme.colors
    val time = rememberFieldClock(state)
    Canvas(modifier.size(BADGE_PITCH * (BADGE_RINGS * 2) + 8.dp)) {
        val pitchPx = BADGE_PITCH.toPx()
        val t = time()
        for (h in BADGE_HOLES) {
            val v = intensity(state, h.ring * RINGS / BADGE_RINGS, h.angle, t, level).coerceIn(0f, 1f)
            val color = if (v > 0.04f) lerp(colors.hole, colors.holeLit, 0.35f + 0.65f * v) else colors.hole
            drawCircle(color, radius = BADGE_HOLE.toPx() + v * BADGE_GROW.toPx(), center = center + Offset(h.x * pitchPx, h.y * pitchPx))
        }
    }
}

/** The grille folded into one row of dots, for when the transcript or keyboard needs the room. */
@Composable
fun GrilleBand(state: FieldState, modifier: Modifier = Modifier, level: (() -> Float)? = null) {
    val colors = SagoTheme.colors
    val time = rememberFieldClock(state)
    Canvas(modifier.fillMaxWidth().height(12.dp)) {
        val n = 38
        val step = size.width / n
        val t = time()
        for (i in 0 until n) {
            val ring = abs(i - n / 2) / 2.1f
            val v = intensity(state, ring.roundToInt().coerceAtMost(RINGS), (i.toFloat() / n) * 2 * PI.toFloat(), t, level).coerceIn(0f, 1f)
            val color = if (v > 0.04f) lerp(colors.hole, colors.holeLit, 0.35f + 0.65f * v) else colors.hole
            drawCircle(color, radius = 1.8.dp.toPx() + v * 1.6.dp.toPx(), center = Offset(step * (i + 0.5f), size.height / 2))
        }
    }
}

/** Seconds since the state began, ticking every frame for animated states. Static when animations are off. */
@Composable
private fun rememberFieldClock(state: FieldState): () -> Float {
    val context = LocalContext.current
    val animate = remember {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }
    var seconds by remember { mutableFloatStateOf(0f) }
    val moving = state in setOf(FieldState.LOADING, FieldState.LISTENING, FieldState.THINKING, FieldState.ONLINE, FieldState.SPEAKING)
    LaunchedEffect(state, animate) {
        seconds = 0f
        if (!animate || !moving) return@LaunchedEffect
        val start = withFrameNanos { it }
        while (true) withFrameNanos { seconds = (it - start) / 1e9f }
    }
    return if (animate) ({ seconds }) else ({ STATIC_T })
}

private const val STATIC_T = 0.3f

internal fun standInVoice(t: Float) = max(0f, 0.45f + 0.35f * sin(t * 7.1f) * sin(t * 2.3f) + 0.2f * sin(t * 13.7f))
internal fun standInSpeech(t: Float) = (abs(sin(t * 5.2f)) * (0.6f + 0.4f * sin(t * 1.3f).let { it * it })).coerceAtMost(1f)

private fun intensity(state: FieldState, ring: Int, angle: Float, t: Float, level: (() -> Float)?): Float {
    val twoPi = 2 * PI.toFloat()
    return when (state) {
        FieldState.IDLE -> if (ring == 5) 0.9f else 0f
        FieldState.MISSING -> 0f
        FieldState.LOADING -> {
            if (ring != RINGS) 0f else {
                val d = ((t * 1.6f - angle) % twoPi + twoPi) % twoPi
                max(0f, 1f - d / 1.2f)
            }
        }
        FieldState.LISTENING -> {
            val edge = (level?.invoke() ?: standInVoice(t)) * RINGS
            if (ring <= edge) 1f - ring / (RINGS + 1f) * 0.35f else max(0f, 1f - (ring - edge))
        }
        FieldState.THINKING, FieldState.ONLINE -> {
            if (ring < 2) 0.25f else {
                val arm = t * 1.4f
                val d = abs((((angle - arm) % twoPi) + 3 * PI.toFloat()) % twoPi - PI.toFloat())
                max(0f, 1f - d / 0.55f) * (0.35f + 0.65f * ring / RINGS)
            }
        }
        FieldState.SPEAKING -> {
            val e = level?.invoke() ?: standInSpeech(t - ring * 0.05f)
            max(0f, e - ring * 0.07f + 0.25f * cos(ring * 1.1f - t * 9f))
        }
    }
}
