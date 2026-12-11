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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ClaudeChatDialog(image: ByteArray? = null, onClose: () -> Unit) {
    val context = LocalContext.current
    val profile = remember { ServerProfiles(context).selected() }
    val scope = rememberCoroutineScope()
    var prompt by remember { mutableStateOf("") }
    var messages by remember { mutableStateOf(listOf<Pair<String, String>>()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onClose, title = { Text("Ask Claude") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(profile?.name ?: "Select a remote server first")
                if (image != null) Text("Current glasses frame attached. Sending shares it with Claude.")
                LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                    items(messages) { message ->
                        Column(Modifier.padding(vertical = 6.dp)) {
                            Text(message.first, style = MaterialTheme.typography.labelMedium)
                            Text(message.second)
                        }
                    }
                }
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                if (error.isNotEmpty()) Text(error)
                OutlinedTextField(value = prompt, onValueChange = { if (it.length <= (if (image == null) 8000 else 1000)) prompt = it },
                    label = { Text("Question") }, enabled = !busy, maxLines = 4)
                Button(enabled = profile != null && !busy && prompt.isNotBlank(), onClick = {
                    val selected = profile ?: return@Button
                    val question = prompt.trim()
                    prompt = ""
                    busy = true
                    error = ""
                    messages = (messages + ("You" to question)).takeLast(40)
                    scope.launch {
                        try {
                            val token = withContext(Dispatchers.IO) {
                                ServerCredentials(context).load(selected.id) ?: error("Missing server token")
                            }
                            val client = ClaudeChatClient(selected, token)
                            val reply = if (image == null) client.ask(question) else client.askImage(question, image)
                            messages = (messages + ("Claude" to reply)).takeLast(40)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = "Request failed or timed out. Check Claude Code setup before retrying." }
                        finally { busy = false }
                    }
                }) { Text("Send") }
                Text("Closing stops waiting for a reply, but does not cancel server execution.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }, confirmButton = { TextButton(onClick = onClose) { Text("Close") } })
}
