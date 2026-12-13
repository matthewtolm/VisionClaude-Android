package com.meta.wearable.dat.externalsampleapps.cameraaccess

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class PickedPdf(val uri: Uri, val name: String, val size: Long)

private val FAILURE_REASONS = mapOf(
    "encrypted" to "PDF is password protected or encrypted",
    "malformed" to "PDF could not be read",
    "too_many_pages" to "more than 5000 pages",
    "text_too_large" to "too much text",
    "timeout" to "extraction took too long",
    "resource_limit" to "PDF exceeded memory or time limits",
)

private fun statusLine(context: Context, item: DocumentSummary): String {
    val size = Formatter.formatShortFileSize(context, item.bytes)
    val pages = item.pagesTotal
    val status = when (item.status) {
        "queued" -> "Waiting to extract"
        "extracting" -> if (pages != null) "Extracting ${item.pagesDone}/$pages pages" else "Extracting"
        "ready" -> "$pages pages" + if (item.pagesNeedingOcr > 0) " · ${item.pagesNeedingOcr} scanned/image pages" else ""
        else -> "Failed: " + (FAILURE_REASONS[item.reason] ?: (item.reason ?: "unknown"))
    }
    return listOfNotNull(status, size, item.revision?.let { "Rev $it" }, item.language).joinToString(" · ")
}

private fun uploadFailure(error: Exception): String = when ((error as? DocumentHttpException)?.code) {
    413 -> "Upload failed: the PDF is larger than 200 MB."
    415 -> "Upload failed: the file is not a PDF."
    422 -> "Upload failed: check the title and language tag."
    429 -> "Upload refused: another upload or too many extractions are in progress."
    507 -> "Upload refused: server document storage is full."
    else -> "Upload failed. Check the server connection."
}

private fun describe(context: Context, uri: Uri): PickedPdf? {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (!cursor.moveToFirst()) return null
        val name = cursor.getString(0) ?: "document.pdf"
        val size = if (cursor.isNull(1)) -1L else cursor.getLong(1)
        return PickedPdf(uri, name, size)
    }
    return null
}

@Composable
fun DocumentsDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val profile = remember { ServerProfiles(context).selected() }
    val scope = rememberCoroutineScope()
    var list by remember { mutableStateOf<DocumentList?>(null) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    var picked by remember { mutableStateOf<PickedPdf?>(null) }
    var uploadProgress by remember { mutableStateOf<Pair<Long, Long>?>(null) }
    var confirmDelete by remember { mutableStateOf<DocumentSummary?>(null) }

    suspend fun client(): DocumentsClient {
        val selected = profile ?: error("No server")
        val token = withContext(Dispatchers.IO) {
            ServerCredentials(context).load(selected.id) ?: error("Missing server token")
        }
        return DocumentsClient(selected, token)
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val file = describe(context, uri)
            when {
                file == null -> message = "The selected file could not be read."
                file.size > MAX_DOCUMENT_BYTES -> message = "This PDF is larger than 200 MB and cannot be uploaded."
                else -> picked = file
            }
        }
    }

    LaunchedEffect(profile, refresh) {
        busy = true
        try {
            if (profile == null) message = "Select a remote server first."
            else list = client().list()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = "Documents unavailable. Check the server connection." }
        finally { busy = false }
        // Poll while extractions are running so progress stays current.
        while (list?.documents?.any { it.status == "queued" || it.status == "extracting" } == true) {
            delay(3000)
            try { list = client().list() } catch (e: CancellationException) { throw e } catch (_: Exception) { break }
        }
    }

    AlertDialog(onDismissRequest = { if (uploadProgress == null) onClose() },
        title = { Text("Documents") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                val progress = uploadProgress
                if (progress != null) {
                    val (sent, total) = progress
                    if (total > 0) LinearProgressIndicator(progress = { (sent.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Text("Uploading " + Formatter.formatShortFileSize(context, sent) +
                        if (total > 0) " of " + Formatter.formatShortFileSize(context, total) else "")
                }
                if (message.isNotEmpty()) Text(message)
                val current = list
                if (current != null) {
                    Text("Storage: " + Formatter.formatShortFileSize(context, current.usedBytes) + " of " +
                        Formatter.formatShortFileSize(context, current.quotaBytes), style = MaterialTheme.typography.bodySmall)
                    if (current.documents.isEmpty())
                        Text("No documents yet. Upload a service manual, wiring diagram or datasheet PDF so Claude can search it and cite pages.")
                    LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                        items(current.documents) { item ->
                            ListItem(
                                headlineContent = { Text(item.title) },
                                supportingContent = { Text(statusLine(context, item)) },
                                trailingContent = {
                                    TextButton(enabled = !busy && uploadProgress == null, onClick = { confirmDelete = item }) { Text("Delete") }
                                }
                            )
                        }
                    }
                }
                Text("Only upload documents you are permitted to use. Originals are kept unchanged on your server.",
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(enabled = uploadProgress == null, onClick = onClose) { Text("Close") } },
        dismissButton = {
            Row {
                TextButton(enabled = !busy && profile != null && uploadProgress == null, onClick = { refresh++ }) { Text("Refresh") }
                TextButton(enabled = !busy && profile != null && uploadProgress == null,
                    onClick = { message = ""; picker.launch(arrayOf("application/pdf")) }) { Text("Upload PDF") }
            }
        })

    val file = picked
    if (file != null) {
        UploadDetailsDialog(file, context, onCancel = { picked = null }, onUpload = { title, language, revision, garageId ->
            picked = null
            scope.launch {
                message = ""
                uploadProgress = 0L to file.size
                try {
                    var shown = 0L
                    client().upload(context.contentResolver, file.uri, file.size, title, language, revision, garageId) { sent ->
                        // Throttle UI updates to about one per MiB.
                        if (sent - shown >= 1048576 || sent == file.size) { shown = sent; uploadProgress = sent to file.size }
                    }
                    message = "Uploaded. Text extraction runs on the server."
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = uploadFailure(e) }
                finally { uploadProgress = null; refresh++ }
            }
        })
    }

    val pending = confirmDelete
    if (pending != null) {
        AlertDialog(onDismissRequest = { confirmDelete = null },
            title = { Text("Delete ${pending.title}?") },
            text = { Text("This permanently removes the PDF and its extracted text from the server. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    scope.launch {
                        busy = true
                        try { client().delete(pending.id); refresh++ }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { message = "Delete failed; the document was kept." }
                        finally { busy = false }
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
    }
}

@Composable
private fun UploadDetailsDialog(
    file: PickedPdf, context: Context, onCancel: () -> Unit,
    onUpload: (String, String?, String?, java.util.UUID?) -> Unit
) {
    val profile = remember { ServerProfiles(context).selected() }
    var title by remember { mutableStateOf(file.name.removeSuffix(".pdf").removeSuffix(".PDF").take(200)) }
    var language by remember { mutableStateOf("") }
    var revision by remember { mutableStateOf("") }
    var garage by remember { mutableStateOf<List<GarageSummary>>(emptyList()) }
    var linked by remember { mutableStateOf<GarageSummary?>(null) }
    var showGarage by remember { mutableStateOf(false) }

    LaunchedEffect(profile) {
        try {
            val selected = profile ?: return@LaunchedEffect
            val token = withContext(Dispatchers.IO) { ServerCredentials(context).load(selected.id) } ?: return@LaunchedEffect
            garage = GarageClient(selected, token).list()
        } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }

    val languageValid = language.isBlank() || Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{1,8}){0,6}").matches(language.trim())
    AlertDialog(onDismissRequest = onCancel,
        title = { Text("Upload PDF") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(file.name + " · " + if (file.size >= 0) Formatter.formatShortFileSize(context, file.size) else "size unknown")
                OutlinedTextField(value = title, onValueChange = { title = it.take(200) }, label = { Text("Title") }, singleLine = true)
                OutlinedTextField(value = revision, onValueChange = { revision = it.take(64) }, label = { Text("Revision (optional)") }, singleLine = true)
                OutlinedTextField(value = language, onValueChange = { language = it.take(35) }, singleLine = true,
                    label = { Text("Document language, e.g. en, de-DE (optional)") }, isError = !languageValid)
                if (garage.isNotEmpty()) {
                    TextButton(onClick = { showGarage = !showGarage }) {
                        Text("Vehicle: " + (linked?.name ?: "none"))
                    }
                    if (showGarage) {
                        TextButton(onClick = { linked = null; showGarage = false }) { Text("No vehicle") }
                        for (item in garage) TextButton(onClick = { linked = item; showGarage = false }) { Text(item.name) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = title.isNotBlank() && languageValid, onClick = {
                onUpload(title.trim(), language.trim().ifEmpty { null }, revision.trim().ifEmpty { null }, linked?.id)
            }) { Text("Upload") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } })
}
