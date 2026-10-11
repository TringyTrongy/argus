package dev.argus.app.ui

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.argus.app.R
import dev.argus.app.settings.HistoryMode
import dev.argus.app.settings.ModelChoice

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: ConversationViewModel, onBack: () -> Unit) {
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
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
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
