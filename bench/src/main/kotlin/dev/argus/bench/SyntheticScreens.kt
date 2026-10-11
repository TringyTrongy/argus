package dev.argus.bench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Stand-ins for real app screens, rendered by the bench and captured as screenshots for T1.
 * They carry the same facts as [Fixtures.Screen.screenText] so answers can be scored.
 */
@Composable
fun SyntheticScreen(id: String) {
    MaterialTheme(colorScheme = lightColorScheme()) {
        Box(Modifier.fillMaxSize().background(Color.White).safeDrawingPadding()) {
            when (id) {
                "settings" -> SettingsScreen()
                "chat" -> ChatScreen()
                "article" -> ArticleScreen()
            }
        }
    }
}

@Composable
private fun SettingsScreen() {
    Column(Modifier.fillMaxSize()) {
        Text("Internet", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(24.dp))
        ListItem(headlineContent = { Text("Airplane mode") }, trailingContent = { Switch(checked = false, onCheckedChange = null) })
        HorizontalDivider()
        ListItem(headlineContent = { Text("Wi-Fi") }, trailingContent = { Switch(checked = true, onCheckedChange = null) })
        ListItem(
            headlineContent = { Text("Harbor-5G", fontWeight = FontWeight.SemiBold) },
            supportingContent = { Text("Connected · Excellent signal") },
        )
        ListItem(headlineContent = { Text("Cafe_Guest") }, supportingContent = { Text("Saved") })
        ListItem(headlineContent = { Text("Linksys-82") }, supportingContent = { Text("Saved") })
        HorizontalDivider()
        ListItem(headlineContent = { Text("Mobile data") }, supportingContent = { Text("Jio 5G · 3.4 GB used this month") })
        ListItem(headlineContent = { Text("Battery") }, supportingContent = { Text("62% · about 9 h left") })
    }
}

@Composable
private fun ChatScreen() {
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Priya", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 12.dp))
        Bubble("Dinner at 7:30 at Saravana Bhavan, Mylapore?", mine = false)
        Bubble("Please bring the concert tickets", mine = false)
        Bubble("Sure, see you there", mine = true)
        Bubble("Table is booked for 4 people", mine = false)
    }
}

@Composable
private fun Bubble(text: String, mine: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Text(
            text,
            modifier = Modifier
                .widthIn(max = 280.dp)
                .background(if (mine) Color(0xFFD7E3FF) else Color(0xFFEDEDED), RoundedCornerShape(18.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

@Composable
private fun ArticleScreen() {
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text("City News", style = MaterialTheme.typography.labelLarge, color = Color(0xFF8A1C1C))
        Spacer(Modifier.height(8.dp))
        Text("Council approves 12 new bus routes", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))
        Text(
            "The city council on Tuesday approved 12 new bus routes covering the eastern suburbs. " +
                "The plan will cost 48 crore rupees and adds 140 buses to the fleet.",
            style = MaterialTheme.typography.bodyLarge,
        )
        Spacer(Modifier.height(12.dp))
        Text("Service on the first routes starts on 3 March.", style = MaterialTheme.typography.bodyLarge)
    }
}
