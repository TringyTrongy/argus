package dev.sago.app.ui

import dev.sago.app.chat.Formulas

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.sago.app.R
import dev.sago.app.data.Speaker
import dev.sago.app.data.Turn
import dev.sago.app.data.TurnDetails
import dev.sago.app.data.TurnStatus
import dev.sago.app.ui.theme.SagoTheme
import dev.sago.app.ui.theme.answer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val TIME = SimpleDateFormat("HH:mm", Locale.getDefault())
private const val TABULAR = "tnum"

/**
 * One turn on the tuning scale: a tick, the time and speaker in a narrow column, then the text.
 * Sago's turns open their details on tap.
 */
@Composable
fun TurnRow(turn: Turn, latest: Boolean, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val sago = turn.speaker == Speaker.SAGO
    val tick = scheme.outline
    val tappable = sago && turn.details != null
    Column(
        modifier
            .fillMaxWidth()
            .then(if (tappable) Modifier.clickable(role = Role.Button, onClick = onToggle) else Modifier)
            .padding(vertical = 12.dp),
    ) {
        Row {
            Column(
                Modifier
                    .width(44.dp)
                    .drawBehind {
                        // The tick on the scale, out in the left margin.
                        val y = 10.dp.toPx()
                        drawLine(tick, Offset(-20.dp.toPx(), y), Offset(-8.dp.toPx(), y), strokeWidth = 1.dp.toPx())
                    },
            ) {
                val small = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TABULAR)
                Text(TIME.format(Date(turn.atMillis)), style = small, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp))
                Text(
                    stringResource(if (sago) R.string.speaker_sago else R.string.speaker_you),
                    style = small.copy(fontWeight = if (sago) FontWeight.Medium else FontWeight.Normal),
                    color = if (sago) scheme.onSurface else scheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                turn.imagePath?.let { SharedImage(it) }
                TurnText(turn, latest)
                Marks(turn)
            }
        }
        if (expanded && turn.details != null) Details(turn.details, Modifier.padding(start = 56.dp, top = 10.dp))
    }
}

@Composable
private fun TurnText(turn: Turn, latest: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val style = if (latest && turn.speaker == Speaker.SAGO) MaterialTheme.typography.answer else MaterialTheme.typography.bodyLarge
    val color = if (turn.speaker == Speaker.USER) scheme.onSurfaceVariant else scheme.onSurface
    if (turn.text.isEmpty()) return
    val cut = turn.spokenChars?.takeIf { turn.status == TurnStatus.INTERRUPTED && it in 1 until turn.text.length }
    if (cut == null) {
        Text(Formulas.forDisplay(turn.text), style = style, color = color)
        return
    }
    // Interrupted: the spoken part as usual, an orange cut mark, the unspoken tail dimmed (kept, not retracted).
    val text = buildAnnotatedString {
        append(Formulas.forDisplay(turn.text.substring(0, cut)))
        appendInlineContent(CUT, "|")
        withStyle(SpanStyle(color = scheme.onSurfaceVariant.copy(alpha = 0.72f))) { append(Formulas.forDisplay(turn.text.substring(cut))) }
    }
    val mark = scheme.primary
    Text(
        text,
        style = style,
        color = color,
        inlineContent = mapOf(
            CUT to InlineTextContent(Placeholder(0.5.em, 1.em, PlaceholderVerticalAlign.TextCenter)) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(Modifier.width(1.dp).height(18.dp).background(mark))
                }
            },
        ),
    )
}

private const val CUT = "cut"

@Composable
private fun Marks(turn: Turn) {
    val scheme = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelMedium
    val line: (@Composable () -> Unit)? = when {
        turn.status == TurnStatus.FAILED -> { { Text(stringResource(R.string.mark_failed, turn.error.orEmpty()), style = style, color = scheme.error) } }
        turn.status == TurnStatus.STOPPED -> { { Text(stringResource(R.string.mark_stopped), style = style, color = scheme.onSurfaceVariant) } }
        turn.status == TurnStatus.INTERRUPTED -> { { Text(stringResource(R.string.mark_interrupted), style = style, color = scheme.onSurfaceVariant) } }
        turn.details?.usedInternet == true -> { {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(scheme.tertiary))
                Text(pluralStringResource(R.plurals.mark_searches, turn.details.searches, turn.details.searches), style = style, color = scheme.onSurfaceVariant)
            }
        } }
        turn.details?.offline == true -> { { Text(stringResource(R.string.mark_offline), style = style, color = scheme.onSurfaceVariant) } }
        else -> null
    }
    line?.let { Box(Modifier.padding(top = 6.dp)) { it() } }
}

@Composable
private fun SharedImage(path: String) {
    val bitmap by produceState<ImageBitmap?>(null, path) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 360 && bounds.outHeight / (sample * 2) >= 360) sample *= 2
                BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
            }.getOrNull()
        }
    }
    val shape = RoundedCornerShape(10.dp)
    val b = bitmap
    Box(
        Modifier
            .padding(top = 2.dp, bottom = 8.dp)
            .widthIn(max = 160.dp)
            .clip(shape)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape),
    ) {
        if (b != null) {
            Image(
                b, stringResource(R.string.cd_shared_image), contentScale = ContentScale.Fit,
                modifier = Modifier.widthIn(max = 160.dp),
            )
        } else {
            Box(Modifier.size(120.dp).background(MaterialTheme.colorScheme.surfaceContainer))
        }
    }
}

/** Model, where it ran, and the turn's timing drawn to scale. */
@Composable
private fun Details(d: TurnDetails, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val hole = SagoTheme.colors.hole
    val row = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = TABULAR)
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(d.model, style = row, color = scheme.onSurfaceVariant)
            Text(
                stringResource(if (d.usedInternet) R.string.mark_online else R.string.details_on_phone),
                style = row.copy(fontWeight = FontWeight.Medium), color = scheme.onSurface,
            )
        }
        val first = d.firstTokenMs ?: d.totalMs
        val sentence = (d.firstSentenceMs ?: d.totalMs).coerceAtLeast(first)
        val total = d.totalMs.coerceAtLeast(sentence).coerceAtLeast(1.0)
        val ink = scheme.onSurfaceVariant
        val key = scheme.primary
        val tickColor = scheme.outline
        Canvas(Modifier.fillMaxWidth().height(22.dp).padding(vertical = 0.dp)) {
            val w = size.width
            fun x(ms: Double) = (ms / total * w).toFloat()
            val top = 6.dp.toPx()
            val h = 8.dp.toPx()
            val r = CornerRadius(2.dp.toPx())
            drawRoundRect(hole, Offset(0f, top), Size(x(first), h), r)
            drawRoundRect(key, Offset(x(first), top), Size(x(sentence) - x(first), h), r)
            drawRoundRect(ink, Offset(x(sentence), top), Size(w - x(sentence), h), r)
            for (ms in listOf(0.0, first, sentence, total)) {
                val px = x(ms).coerceIn(0.5f, w - 0.5f)
                drawLine(tickColor, Offset(px, 0f), Offset(px, 20.dp.toPx()), strokeWidth = 1.dp.toPx())
            }
        }
        val label = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TABULAR, fontWeight = FontWeight.Normal)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(stringResource(R.string.details_sent), style = label, color = ink)
            Text(stringResource(R.string.details_first_word, "%.0f".format(first)), style = label, color = ink)
            if (d.firstSentenceMs != null) Text(stringResource(R.string.details_first_sentence, "%.1f".format(sentence / 1000)), style = label, color = ink)
            Text(stringResource(R.string.details_total, "%.1f".format(total / 1000)), style = label, color = ink)
        }
        Spacer(Modifier.height(8.dp))
        d.spokenMs?.let {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.details_spoken), style = row, color = ink)
                Text(stringResource(R.string.details_after_you, "%.1f".format(it / 1000)), style = row.copy(fontWeight = FontWeight.Medium), color = scheme.onSurface)
            }
        }
        d.heardMs?.let {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.details_heard), style = row, color = ink)
                Text(stringResource(R.string.details_after_you, "%.1f".format(it / 1000)), style = row.copy(fontWeight = FontWeight.Medium), color = scheme.onSurface)
            }
        }
        d.prefillTokens?.let {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.details_reading), style = row, color = ink)
                Text(stringResource(R.string.details_reading_value, it), style = row.copy(fontWeight = FontWeight.Medium), color = scheme.onSurface)
            }
        }
        d.decodeTokPerSec?.let {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.details_speed), style = row, color = ink)
                Text(stringResource(R.string.details_speed_value, "%.1f".format(it)), style = row.copy(fontWeight = FontWeight.Medium), color = scheme.onSurface)
            }
        }
    }
}
