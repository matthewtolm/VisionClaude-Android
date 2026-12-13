package com.meta.wearable.dat.externalsampleapps.cameraaccess

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.meta.wearable.dat.externalsampleapps.cameraaccess.network.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** Manual VIN lookup site, opened in the user's browser. The app never fetches it. */
private const val MANUAL_VIN_LOOKUP = "https://www.vindecoderz.com/"

private val SOURCE_LABELS = mapOf(
    "user" to "entered by you", "camera_observed" to "seen by camera",
    "document" to "from document", "decoded" to "decoded"
)

private fun sourceLabel(source: String) = SOURCE_LABELS[source] ?: source

@Composable
fun GarageDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val profile = remember { ServerProfiles(context).selected() }
    val scope = rememberCoroutineScope()
    var summaries by remember { mutableStateOf<List<GarageSummary>>(emptyList()) }
    var detail by remember { mutableStateOf<GarageDetail?>(null) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    var confirmDelete by remember { mutableStateOf<GarageDetail?>(null) }

    suspend fun client(): GarageClient {
        val selected = profile ?: error("No server")
        val token = withContext(Dispatchers.IO) {
            ServerCredentials(context).load(selected.id) ?: error("Missing server token")
        }
        return GarageClient(selected, token)
    }

    fun perform(action: suspend (GarageClient) -> Unit, failure: String) {
        scope.launch {
            busy = true
            message = ""
            try { action(client()) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = failure }
            finally { busy = false }
        }
    }

    LaunchedEffect(profile, refresh) {
        busy = true
        message = ""
        try {
            if (profile == null) message = "Select a remote server first."
            else summaries = client().list()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = "Garage unavailable. Check the server connection." }
        finally { busy = false }
    }

    val shown = detail
    AlertDialog(onDismissRequest = onClose,
        title = { Text(if (shown == null) "Garage" else shown.name) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                if (message.isNotEmpty()) Text(message)
                if (shown == null) {
                    if (!busy && message.isEmpty() && summaries.isEmpty())
                        Text("No vehicles or equipment saved yet. Ask Claude to add one, for example by reading a VIN plate.")
                    LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        items(summaries) { item ->
                            val line = listOfNotNull(item.year?.value, item.make?.value, item.model?.value).joinToString(" ")
                            ListItem(
                                headlineContent = { Text(if (item.active) item.name + " (Active)" else item.name) },
                                supportingContent = { Text(if (line.isEmpty()) item.category else "$line · ${item.category}") },
                                modifier = Modifier.clickable(enabled = !busy) {
                                    perform({ detail = it.get(item.id) }, "Profile unavailable.")
                                }
                            )
                        }
                    }
                } else {
                    GarageDetailContent(shown, context)
                }
            }
        },
        confirmButton = {
            if (shown == null) TextButton(onClick = onClose) { Text("Close") }
            else TextButton(onClick = { detail = null; refresh++ }) { Text("Back") }
        },
        dismissButton = {
            if (shown == null) {
                TextButton(enabled = !busy && profile != null, onClick = { refresh++ }) { Text("Refresh") }
            } else {
                Row {
                    TextButton(enabled = !busy, onClick = {
                        val target: UUID? = if (shown.active) null else shown.id
                        perform({ it.setActive(target); detail = it.get(shown.id) }, "Could not change the active vehicle.")
                    }) { Text(if (shown.active) "Clear active" else "Set active") }
                    TextButton(enabled = !busy, onClick = { confirmDelete = shown }) { Text("Delete") }
                }
            }
        })

    val pending = confirmDelete
    if (pending != null) {
        AlertDialog(onDismissRequest = { confirmDelete = null },
            title = { Text("Delete ${pending.name}?") },
            text = { Text("This permanently removes the profile and its repair history from the server. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    perform({ it.delete(pending.id); detail = null; refresh++ }, "Delete failed; the profile was kept.")
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
    }
}

@Composable
private fun GarageDetailContent(detail: GarageDetail, context: Context) {
    Text(detail.category + if (detail.active) " · Active" else "")
    if (detail.fields.isEmpty()) Text("No details recorded yet.")
    for ((label, value) in detail.fields) {
        Text("$label: ${value.value}  (${sourceLabel(value.source)})")
    }
    val vin = detail.vin
    if (vin != null) {
        HorizontalDivider()
        Text(when (detail.vinCheck) {
            "match" -> "VIN check digit matches."
            "mismatch" -> "VIN check digit does not match. Re-check the VIN; some non-US VINs do not use a check digit."
            else -> "VIN check digit not evaluated."
        }, style = MaterialTheme.typography.bodySmall)
        if (detail.modelYearCandidates.isNotEmpty())
            Text("Year code fits: " + detail.modelYearCandidates.joinToString(" or "), style = MaterialTheme.typography.bodySmall)
        Row {
            TextButton(onClick = { copyToClipboard(context, vin) }) { Text("Copy VIN") }
            TextButton(onClick = { openManualLookup(context) }) { Text("Open in vindecoderz.com") }
        }
    }
    if (detail.notes != null) Text("Notes: " + detail.notes)
    Text("Repair history entries: ${detail.repairCount}", style = MaterialTheme.typography.bodySmall)
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("VIN", text))
}

private fun openManualLookup(context: Context) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(MANUAL_VIN_LOOKUP)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try { context.startActivity(intent) } catch (_: ActivityNotFoundException) { }
}
