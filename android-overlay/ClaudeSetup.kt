package com.meta.wearable.dat.externalsampleapps.cameraaccess

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.meta.wearable.dat.externalsampleapps.cameraaccess.network.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

@Composable
fun ClaudeSetupDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val profile = remember { ServerProfiles(context).selected() }
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("Not checked") }
    var busy by remember { mutableStateOf(false) }
    var usage by remember { mutableStateOf("Not checked") }
    var usageBusy by remember { mutableStateOf(false) }
    var localBudget by remember { mutableStateOf("Not checked") }
    AlertDialog(onDismissRequest = onClose, title = { Text("Claude Code setup") },
        text = {
            Column(modifier = androidx.compose.ui.Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Server: " + (profile?.name ?: "Select a remote server first"))
                Text("Sign in directly on your personal server using the official Claude Code CLI.")
                Text("claude auth login")
                Text("Verify in the server terminal: claude auth status")
                Text("Claude account: not verified by this app")
                Text("Channel: " + status)
                HorizontalDivider()
                Text("Usage and spending protection", style = MaterialTheme.typography.titleMedium)
                Text("Additional Claude spending target: \$0 (not verified)")
                Text("Usage suspension: " + usage)
                Text("Remaining allowance: unknown (no provider telemetry)")
                Text("Local request limits (this server, not your Claude quota): " + localBudget)
                Text("Disable extra usage and automatic reload in your Claude account.")
                TextButton(enabled = profile != null && !usageBusy, onClick = {
                    val selected = profile ?: return@TextButton
                    usageBusy = true
                    usage = "Checking..."
                    scope.launch {
                        try {
                            val token = withContext(Dispatchers.IO) {
                                ServerCredentials(context).load(selected.id) ?: error("Missing token")
                            }
                            val result = ClaudeChatClient(selected, token).usageStatus()
                            usage = describeUsage(result)
                            localBudget = describeLocalBudget(result)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            usage = "Unknown; unable to verify"
                            localBudget = "Unknown"
                        }
                        finally { usageBusy = false }
                    }
                }) { Text(if (usageBusy) "Checking usage..." else "Check usage protection") }
                HorizontalDivider()
                TextButton(enabled = profile != null && !busy, onClick = {
                    val selected = profile ?: return@TextButton
                    busy = true
                    scope.launch {
                        try {
                            status = withContext(Dispatchers.IO) {
                                val token = ServerCredentials(context).load(selected.id) ?: error("Missing token")
                                val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                                    .callTimeout(10, TimeUnit.SECONDS).build()
                                val request = Request.Builder().url(selected.baseUrl + "claude/status")
                                    .header("Authorization", "Bearer " + token).build()
                                client.newCall(request).execute().use { response ->
                                    check(response.isSuccessful)
                                    val bytes = response.peekBody(8193).bytes()
                                    check(bytes.size <= 8192)
                                    if (JSONObject(bytes.toString(Charsets.UTF_8)).getBoolean("channel_available"))
                                        "Process reachable; account not verified"
                                    else "Server reachable; channel unavailable"
                                }
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { status = "Unable to verify server connection" }
                        finally { busy = false }
                    }
                }) { Text(if (busy) "Checking..." else "Check connection") }
            }
        }, confirmButton = { TextButton(onClick = onClose) { Text("Done") } })
}


internal fun describeUsage(status: ClaudeUsageStatus): String {
    if (!status.suspended) return "Not suspended; billing not verified"
    return when (status.reason) {
        "provider_exhausted" -> "Suspended: Claude usage limit reached" +
            (status.reportedResetAt?.let { "; reported reset $it (resume requires operator)" } ?: "; resume requires operator")
        "operator" -> "Suspended by server operator"
        "invalid_state" -> "Suspended: server usage state needs operator attention"
        else -> "Suspended"
    }
}

internal fun describeLocalBudget(status: ClaudeUsageStatus): String {
    if (status.windows.isEmpty()) return "Not reported by server"
    val counts = status.windows.joinToString(", ") { "${it.window} ${it.requests}/${it.requestLimit}" }
    return counts + if (status.persistentBudget) "" else " (not persisted)"
}
