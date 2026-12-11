package com.meta.wearable.dat.externalsampleapps.cameraaccess

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.meta.wearable.dat.externalsampleapps.cameraaccess.network.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

@Composable
fun ClaudeSessionsDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val profile = remember { ServerProfiles(context).selected() }
    var names by remember { mutableStateOf<List<String>>(emptyList()) }
    var active by remember { mutableStateOf<ClaudeActiveSession?>(null) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    LaunchedEffect(profile, refresh) {
        busy = true
        error = ""
        names = emptyList()
        active = null
        try {
            if (profile == null) {
                error = "Select a remote server first."
            } else {
                val token = withContext(Dispatchers.IO) {
                    ServerCredentials(context).load(profile.id) ?: error("Missing server token")
                }
                val client = ClaudeChatClient(profile, token)
                try { active = client.activeSession() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { active = null }
                names = client.sessions()
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "Conversation catalog unavailable. Check server and Claude setup." }
        finally { busy = false }
    }
    AlertDialog(onDismissRequest = onClose, title = { Text("Saved Claude conversations") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(profile?.name ?: "No server selected")
                if (!busy) {
                    val status = active
                    Text(when {
                        status == null -> "Active conversation status unavailable"
                        !status.ready -> "Claude channel not initialized"
                        status.name == null -> "Claude connected; conversation name unknown"
                        else -> "Active conversation: " + status.name
                    })
                }
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                if (error.isNotEmpty()) Text(error)
                if (!busy && error.isEmpty() && names.isEmpty()) Text("No saved conversations.")
                LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                    items(names) { name -> Text(if (active?.name == name) "$name (Active)" else name, modifier = Modifier.padding(vertical = 8.dp)) }
                }
                Text("Read-only catalog. Switching the active Claude conversation is not available yet.",
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        dismissButton = { TextButton(enabled = !busy && profile != null, onClick = { refresh++ }) { Text("Refresh") } })
}
