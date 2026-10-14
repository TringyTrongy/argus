package dev.sago.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import dev.sago.app.voice.WakeState
import android.app.role.RoleManager
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sago.app.R
import dev.sago.app.graph
import dev.sago.app.settings.HistoryMode
import dev.sago.app.settings.ModelChoice
import dev.sago.app.settings.SearchProvider

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: ConversationViewModel, onBack: () -> Unit, onSetup: () -> Unit, onVoice: () -> Unit) {
    val ui by vm.state.collectAsStateWithLifecycle()
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.cd_back)) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState())) {
            val context = LocalContext.current
            val holder = remember(ui) { context.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT) }
            Section(stringResource(R.string.settings_assistant)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .clickable { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            stringResource(if (holder) R.string.settings_assistant_on else R.string.settings_assistant_off),
                            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            stringResource(if (holder) R.string.settings_assistant_on_sub else R.string.settings_assistant_off_sub),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                // "Hey Sago" lives here too, not only in the setup checklist, where it was hard to find.
                val wakeOn by vm.wakeWordEnabled.collectAsStateWithLifecycle()
                val wakeState by vm.wakeState.collectAsStateWithLifecycle()
                val mic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .toggleable(value = wakeOn, enabled = mic, role = Role.Switch, onValueChange = vm::setWakeWord)
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.setup_wake), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            stringResource(
                                when {
                                    wakeOn && wakeState == WakeState.MISSING_MODEL -> R.string.setup_wake_missing
                                    !holder -> R.string.setup_wake_needs_assistant
                                    else -> R.string.setup_wake_detail
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(16.dp))
                    Switch(checked = wakeOn, onCheckedChange = null, enabled = mic)
                }
                val trained by context.graph.voiceId.enrolled.collectAsStateWithLifecycle()
                val onlyMine by context.graph.settings.onlyMyVoice.collectAsStateWithLifecycle()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .clickable(onClick = onVoice)
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(stringResource(R.string.settings_voice_id), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            stringResource(
                                when {
                                    trained && onlyMine -> R.string.settings_voice_id_on
                                    trained -> R.string.settings_voice_id_trained
                                    else -> R.string.settings_voice_id_off
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                // Android leaves accessibility services to the user: this opens the page to turn it on or off.
                val control by dev.sago.app.device.SagoAccessibilityService.connected.collectAsStateWithLifecycle()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .clickable { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.settings_screen_control), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            stringResource(if (control) R.string.settings_screen_control_on else R.string.settings_screen_control_off),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(16.dp))
                    Switch(checked = control, onCheckedChange = null)
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(onClick = onSetup)
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.settings_setup), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            // Voices are judged by ear: tapping one makes it Sago's voice and says a sample with it.
            val voices by vm.voices.collectAsStateWithLifecycle()
            val voiceId by vm.voiceId.collectAsStateWithLifecycle()
            val switching by vm.voiceSwitching.collectAsStateWithLifecycle()
            val firstMs by vm.voiceFirstAudioMs.collectAsStateWithLifecycle()
            if (voices.isNotEmpty()) {
                Section(stringResource(R.string.settings_voice)) {
                    Text(
                        stringResource(R.string.settings_voice_sub),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                    )
                    for (v in voices) {
                        val ms = firstMs[v.id]
                        val detail = when {
                            switching == v.id -> stringResource(R.string.settings_voice_sampling)
                            ms != null -> stringResource(R.string.settings_voice_measured, v.detail, ms / 1000)
                            else -> v.detail
                        }
                        Choice(v.label, detail, voiceId == v.id) { vm.selectVoice(v.id) }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            Section(stringResource(R.string.settings_conversations)) {
                Choice(
                    stringResource(R.string.settings_single), stringResource(R.string.settings_single_sub),
                    ui.historyMode == HistoryMode.SINGLE_THREAD,
                ) { vm.setHistoryMode(HistoryMode.SINGLE_THREAD) }
                Choice(
                    stringResource(R.string.settings_history), stringResource(R.string.settings_history_sub),
                    ui.historyMode == HistoryMode.HISTORY,
                ) { vm.setHistoryMode(HistoryMode.HISTORY) }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            val provider by vm.searchProvider.collectAsStateWithLifecycle()
            Section(stringResource(R.string.settings_search)) {
                Text(
                    stringResource(R.string.settings_search_sub),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
                for (p in SearchProvider.entries) {
                    val sub = when (p) {
                        SearchProvider.FREE -> R.string.settings_search_free_sub
                        SearchProvider.EXA -> R.string.settings_search_exa_sub
                        SearchProvider.BRAVE -> R.string.settings_search_brave_sub
                        SearchProvider.OFF -> R.string.settings_search_off_sub
                    }
                    Choice(p.label, stringResource(sub), provider == p) { vm.setSearchProvider(p) }
                }
                TextSetting(stringResource(R.string.settings_home_city), stringResource(R.string.settings_home_city_sub), vm.homeCity) { vm.homeCity = it }
                KeyField(stringResource(R.string.settings_exa_key), vm.exaKey) { vm.exaKey = it }
                KeyField(stringResource(R.string.settings_brave_key), vm.braveKey) { vm.braveKey = it }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Section(stringResource(R.string.settings_model)) {
                for (choice in ModelChoice.entries) {
                    val sub = when (choice) {
                        ModelChoice.AUTO -> R.string.settings_model_auto_sub
                        ModelChoice.E2B -> R.string.settings_model_e2b_sub
                        ModelChoice.E4B -> R.string.settings_model_e4b_sub
                    }
                    Choice(choice.label, stringResource(sub), ui.model == choice) { vm.setModel(choice) }
                }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(Modifier.padding(vertical = 8.dp).selectableGroup()) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 4.dp),
        )
        content()
    }
}

/** An API key: masked, saved as it is typed, never shown back in full. */
@Composable
private fun KeyField(label: String, initial: String, onSave: (String) -> Unit) {
    var value by rememberSaveable { mutableStateOf(initial) }
    OutlinedTextField(
        value = value,
        onValueChange = {
            value = it
            onSave(it)
        },
        label = { Text(label) },
        supportingText = { if (value.isNotBlank()) Text(stringResource(R.string.settings_key_saved)) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp),
    )
}

/** A plain text setting, saved as it is typed. */
@Composable
private fun TextSetting(label: String, supporting: String, initial: String, onSave: (String) -> Unit) {
    var value by rememberSaveable { mutableStateOf(initial) }
    OutlinedTextField(
        value = value,
        onValueChange = {
            value = it
            onSave(it)
        },
        label = { Text(label) },
        supportingText = { Text(supporting) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp),
    )
}

@Composable
private fun Choice(title: String, subtitle: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = MaterialTheme.colorScheme.primary))
        Spacer(Modifier.width(16.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
