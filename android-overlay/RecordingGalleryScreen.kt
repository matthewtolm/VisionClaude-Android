package com.meta.wearable.dat.externalsampleapps.cameraaccess

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.meta.wearable.dat.externalsampleapps.cameraaccess.network.*
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.VideoDownloader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
fun RecordingGalleryDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val profile = remember { ServerProfiles(context).selected() }
    val token = remember(profile) { profile?.let { runCatching { ServerCredentials(context).load(it.id) }.getOrNull() } }
    val client = remember(profile, token) {
        if (profile != null && token != null) RecordingGalleryClient(profile, token) else null
    }
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf(emptyList<GalleryRecording>()) }
    var next by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var storage by remember { mutableStateOf("") }
    var confirmCleanup by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<GalleryRecording?>(null) }
    var playing by remember { mutableStateOf<java.util.UUID?>(null) }
    fun load(offset: Int) {
        if (busy || client == null) return
        busy = true
        message = ""
        scope.launch {
            try {
                val page = client.list(offset)
                rows = if (offset == 0) page.recordings else (rows + page.recordings).distinctBy { it.id }
                next = page.nextOffset
                if (offset == 0) {
                    try { storage = client.storage() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { storage = "Server storage statistics unavailable" }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "Unable to load recordings" }
            finally { busy = false }
        }
    }
    LaunchedEffect(client) { load(0) }
    if (confirmCleanup && client != null) {
        AlertDialog(onDismissRequest = { confirmCleanup = false }, title = { Text("Clean merged copies?") },
            text = { Text("Delete tracked merged copies older than 24 hours. Original segments and phone Gallery files remain. Avoid cleanup during other downloads.") },
            dismissButton = { TextButton(onClick = { confirmCleanup = false }) { Text("Cancel") } },
            confirmButton = { TextButton(onClick = {
                confirmCleanup = false
                busy = true
                scope.launch {
                    try {
                        val removed = client.cleanupMerged()
                        message = "Removed " + removed + " merged copies"
                        storage = client.storage()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { message = "Cleanup or storage refresh failed; refresh to verify" }
                    finally { busy = false }
                }
            }) { Text("Delete merged copies") } })
        return
    }
    val deleting = pendingDelete
    if (deleting != null && client != null) {
        AlertDialog(onDismissRequest = { pendingDelete = null }, title = { Text("Permanently delete recording?") },
            text = { Text("Delete the original " + deleting.segments.size + " segments from " + profile?.name + "? This cannot be undone. Phone Gallery files and separately merged copies remain.") },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } },
            confirmButton = { TextButton(onClick = {
                pendingDelete = null
                busy = true
                scope.launch {
                    try {
                        client.deleteRecording(deleting.id)
                        rows = rows.filterNot { it.id == deleting.id }
                        next = null
                        message = "Recording deleted. Refresh to load remaining recordings."
                        storage = client.storage()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { message = "Deletion or refresh failed; refresh to verify" }
                    finally { busy = false }
                }
            }) { Text("Permanently delete", color = MaterialTheme.colorScheme.error) } })
        return
    }
    val playingId = playing
    if (playingId != null && profile != null && token != null) {
        RecordingPlaybackDialog(profile, token, playingId) { playing = null }
        return
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text("Remote recordings") },
        text = {
            Column(Modifier.heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(profile?.name ?: "Select a remote server first")
                if (storage.isNotEmpty()) Text(storage, style = MaterialTheme.typography.bodySmall)
                TextButton(enabled = !busy && client != null, onClick = { confirmCleanup = true }) { Text("Clean old merged copies") }
                if (profile != null && token == null) Text("Server credentials unavailable")
                TextButton(enabled = !busy && client != null, onClick = { load(0) }) { Text("Refresh") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotEmpty()) Text(message)
                if (rows.isEmpty() && !busy && client != null) Text("No recordings loaded")
                LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(rows, key = { it.id.toString() }) { row ->
                        Text(DateFormat.getDateTimeInstance().format(Date(row.updatedMs)), style = MaterialTheme.typography.titleSmall)
                        Text(row.status + " · " + row.segments.size + " segments")
                        val first = row.segments.firstOrNull()?.id
                        val preview by produceState<android.graphics.Bitmap?>(null, client, first) {
                            value = null
                            if (client != null && first != null) {
                                try { value = client.thumbnail(first) }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { value = null }
                            }
                        }
                        preview?.let { Image(it.asImageBitmap(), contentDescription = "Recording preview", modifier = Modifier.fillMaxWidth().height(120.dp)) }
                        if (row.status in listOf("completed", "interrupted", "partial") && row.segments.isNotEmpty()) {
                            TextButton(enabled = !busy && client != null && profile != null && token != null, onClick = {
                                if (client != null && profile != null && token != null) {
                                    busy = true
                                    message = if (row.segments.size == 1) "Downloading recording..." else "Merging recording on server..."
                                    scope.launch {
                                        try {
                                            val id = if (row.segments.size == 1) row.segments.first().id else client.merge(row.id)
                                            message = "Downloading complete recording..."
                                            VideoDownloader(profile.baseUrl, token).downloadToGallery(context, id)
                                            message = "Complete recording saved to phone Gallery"
                                        } catch (e: CancellationException) { throw e }
                                        catch (_: Exception) { message = "Merge or download failed; original segments retained" }
                                        finally { busy = false }
                                    }
                                }
                            }) { Text(if (row.segments.size == 1) "Save entire recording" else "Merge and save entire recording") }
                        }
                        row.segments.forEachIndexed { index, segment ->
                            Text("Segment " + (index + 1) + " · " + (segment.bytes / 1048576) + " MiB")
                            TextButton(enabled = !busy && profile != null && token != null && row.status != "recording", onClick = { playing = segment.id }) { Text("Play segment") }
                            TextButton(enabled = !busy && profile != null && token != null && row.status != "recording", onClick = {
                                if (profile != null && token != null) {
                                    busy = true
                                    message = "Downloading video..."
                                    scope.launch {
                                        try {
                                            VideoDownloader(profile.baseUrl, token).downloadToGallery(context, segment.id)
                                            message = "Saved to phone Gallery"
                                        } catch (e: CancellationException) { throw e }
                                        catch (_: Exception) { message = "Download failed; check connection and storage" }
                                        finally { busy = false }
                                    }
                                }
                            }) { Text("Save segment to Gallery") }
                        }
                        if (row.status in listOf("completed", "interrupted", "partial")) {
                            TextButton(enabled = !busy && client != null, onClick = { pendingDelete = row }) { Text("Delete recording", color = MaterialTheme.colorScheme.error) }
                        }
                        HorizontalDivider()
                    }
                    item { if (next != null) TextButton(enabled = !busy, onClick = { next?.let { load(it) } }) { Text("Load more") } }
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = onClose) { Text("Done") } }
    )
}
