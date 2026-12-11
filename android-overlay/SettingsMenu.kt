package com.meta.wearable.dat.externalsampleapps.cameraaccess

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun VisionClaudeSettingsMenu(
    selectedServerName: String?,
    onRemoteServers: () -> Unit,
    onRecording: () -> Unit,
    onBack: () -> Unit
) {
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        TextButton(onClick = onBack) { Text("Back") }
        Text("Settings", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(16.dp))
        ListItem(
            headlineContent = { Text("Remote servers") },
            supportingContent = { Text(selectedServerName ?: "No server selected") },
            trailingContent = { Text("›") },
            modifier = Modifier.clickable(onClick = onRemoteServers)
        )
        HorizontalDivider()
        ListItem(
            headlineContent = { Text("Recording and storage") },
            supportingContent = { Text("Automatic recording and Gallery preferences") },
            trailingContent = { Text("›") },
            modifier = Modifier.clickable(onClick = onRecording)
        )
    }
}
