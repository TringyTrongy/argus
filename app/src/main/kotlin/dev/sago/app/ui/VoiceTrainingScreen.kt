package dev.sago.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sago.app.R
import dev.sago.app.graph
import dev.sago.app.voice.VoiceTraining
import dev.sago.app.voice.VoiceTraining.Step
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.BackHandler

/**
 * "Your voice": the owner reads five sentences so Sago can answer only them. The sentence being
 * read is the largest thing on screen; the grille shows the voice as it is heard.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceTrainingScreen(onBack: () -> Unit) {
    val g = LocalContext.current.graph
    val training = g.training
    val step by training.step.collectAsStateWithLifecycle()
    val only by g.settings.onlyMyVoice.collectAsStateWithLifecycle()
    DisposableEffect(Unit) {
        training.open()
        onDispose { training.cancel() }
    }
    val reading = step is Step.Reading || step is Step.Learning
    // Back while reading stops the recording; it never leaves the mic open.
    BackHandler(enabled = reading) { training.cancel() }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.voice_title)) },
                navigationIcon = {
                    if (reading) IconButton(onClick = training::cancel) { Icon(Icons.Filled.Close, stringResource(R.string.voice_stop)) }
                    else IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.cd_back)) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp),
        ) {
            val field = when (val s = step) {
                is Step.Reading -> if (s.heard) FieldState.LISTENING else FieldState.IDLE
                Step.Learning -> FieldState.THINKING
                is Step.Trained -> if (s.test?.listening == true) FieldState.LISTENING else FieldState.IDLE
                else -> FieldState.IDLE
            }
            Grille(
                state = field,
                level = { training.level },
                label = stringResource(R.string.voice_title),
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp, bottom = 16.dp),
                pitch = 14.dp,
            )
            when (val s = step) {
                Step.Intro -> Intro(onStart = training::start)
                is Step.Reading -> Reading(s, onSkip = training::skip)
                Step.Learning -> Caption(stringResource(R.string.voice_learning))
                is Step.Trained -> Trained(s, only, onTest = training::test, onAgain = training::start, onForget = training::forget, onOnly = g.settings::setOnlyMyVoice)
                is Step.Failed -> {
                    Heading(stringResource(R.string.voice_failed_title))
                    Body(s.reason)
                    Spacer(Modifier.height(16.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Button(onClick = training::start, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.voice_try_again)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Intro(onStart: () -> Unit) {
    Heading(stringResource(R.string.voice_intro_title))
    Body(stringResource(R.string.voice_intro_body))
    Body(stringResource(R.string.voice_intro_note))
    Spacer(Modifier.height(24.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Button(onClick = onStart, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.voice_start)) }
    }
}

@Composable
private fun Reading(s: Step.Reading, onSkip: () -> Unit) {
    Caption(stringResource(if (s.heard) R.string.voice_listening else R.string.voice_waiting))
    Spacer(Modifier.height(16.dp))
    // Progress: one segment per sentence.
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (i in VoiceTraining.SENTENCES.indices) {
            Box(
                Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp))
                    .background(if (i < s.index) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant),
            )
        }
    }
    Spacer(Modifier.height(20.dp))
    Text(
        stringResource(R.string.voice_step, s.index + 1, VoiceTraining.SENTENCES.size),
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        "“${VoiceTraining.SENTENCES[s.index].replace('\'', '’')}”",
        style = MaterialTheme.typography.titleLarge.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal),
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(top = 8.dp),
    )
    Spacer(Modifier.height(24.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onSkip, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.voice_skip)) }
    }
}

@Composable
private fun Trained(s: Step.Trained, only: Boolean, onTest: () -> Unit, onAgain: () -> Unit, onForget: () -> Unit, onOnly: (Boolean) -> Unit) {
    Heading(stringResource(R.string.voice_trained_title))
    Body(
        s.agreement?.let { stringResource(R.string.voice_trained_agreement, (it * 100).toInt()) } ?: stringResource(R.string.voice_trained_body),
    )
    s.test?.let { t ->
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
            if (!t.listening && t.similarity != null) {
                Box(
                    Modifier.size(10.dp).clip(CircleShape)
                        .background(if (t.match) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error),
                )
                Spacer(Modifier.width(10.dp))
            }
            Text(
                when {
                    t.listening -> stringResource(R.string.voice_test_listening)
                    t.similarity == null -> stringResource(R.string.voice_test_none)
                    t.match -> stringResource(R.string.voice_test_you, (t.similarity * 100).toInt())
                    else -> stringResource(R.string.voice_test_not_you, (t.similarity * 100).toInt())
                },
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
    Spacer(Modifier.height(8.dp))
    FilledTonalButton(onClick = onTest, enabled = s.test?.listening != true, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(stringResource(R.string.voice_test))
    }
    Spacer(Modifier.height(32.dp))
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).toggleable(value = only, role = Role.Switch, onValueChange = onOnly).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.voice_only), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(stringResource(R.string.voice_only_sub), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked = only, onCheckedChange = null)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onForget, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.voice_forget)) }
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = onAgain, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.voice_again)) }
    }
}

@Composable
private fun Heading(text: String) = Text(
    text,
    style = MaterialTheme.typography.titleLarge.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal),
    color = MaterialTheme.colorScheme.onSurface,
    modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
)

@Composable
private fun Body(text: String) = Text(
    text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 12.dp),
)

@Composable
private fun Caption(text: String) = Text(
    text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
)
