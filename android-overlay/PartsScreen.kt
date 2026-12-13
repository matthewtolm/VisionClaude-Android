package com.meta.wearable.dat.externalsampleapps.cameraaccess

import android.content.ActivityNotFoundException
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

private const val PARTS_DISCLAIMER =
    "Links found by Claude's web research; prices and availability can change; no automatic purchases."

private val GROUP_LABELS = mapOf(
    "exact_match" to "Exact matches",
    "documented_cross_reference" to "Documented cross-references",
    "visual_candidate" to "Visual candidates (similar looking; fitment not confirmed)"
)

private fun checkedLabel(checkedAt: String): String =
    if (checkedAt.length >= 16) "checked " + checkedAt.substring(0, 10) + " " + checkedAt.substring(11, 16) + " UTC"
    else "checked time unknown"

/** Recent part searches and their listings. Display only: there are no purchase actions. */
@Composable
fun PartsResultsDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val profile = remember { ServerProfiles(context).selected() }
    val scope = rememberCoroutineScope()
    var summaries by remember { mutableStateOf<List<PartSetSummary>>(emptyList()) }
    var detail by remember { mutableStateOf<PartSetDetail?>(null) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    var confirmDelete by remember { mutableStateOf<PartSetDetail?>(null) }

    suspend fun client(): PartsClient {
        val selected = profile ?: error("No server")
        val token = withContext(Dispatchers.IO) {
            ServerCredentials(context).load(selected.id) ?: error("Missing server token")
        }
        return PartsClient(selected, token)
    }

    fun perform(action: suspend (PartsClient) -> Unit, failure: String) {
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
        catch (_: Exception) { message = "Part searches unavailable. Check the server connection." }
        finally { busy = false }
    }

    val shown = detail
    AlertDialog(onDismissRequest = onClose,
        title = { Text(if (shown == null) "Part searches" else "Part search results") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(PARTS_DISCLAIMER, style = MaterialTheme.typography.bodySmall)
                if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                if (message.isNotEmpty()) Text(message)
                if (shown == null) {
                    if (!busy && message.isEmpty() && summaries.isEmpty())
                        Text("No part searches yet. Use Ask Claude with a snapshot and say \"find this part for sale\".")
                    LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        items(summaries) { item ->
                            ListItem(
                                headlineContent = { Text(item.label.ifEmpty { "Part search" }) },
                                supportingContent = {
                                    Text("${item.resultCount} listings · ${item.exactCount} exact · " +
                                        "${item.crossReferenceCount} cross-ref · ${item.visualCount} visual · " +
                                        item.createdAt.take(10))
                                },
                                modifier = Modifier.clickable(enabled = !busy) {
                                    perform({ detail = it.get(item.id) }, "Result set unavailable.")
                                }
                            )
                        }
                    }
                } else {
                    PartsDetailContent(shown, context)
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
                TextButton(enabled = !busy, onClick = { confirmDelete = shown }) { Text("Delete") }
            }
        })

    val pending = confirmDelete
    if (pending != null) {
        AlertDialog(onDismissRequest = { confirmDelete = null },
            title = { Text("Delete this part search?") },
            text = { Text("This permanently removes the saved results from the server. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    perform({ it.delete(pending.id); detail = null; refresh++ }, "Delete failed; the results were kept.")
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
    }
}

@Composable
private fun PartsDetailContent(detail: PartSetDetail, context: Context) {
    if (detail.partNumbers.isNotEmpty()) Text("Part numbers: " + detail.partNumbers.joinToString(", "))
    for (marking in detail.markings) Text("Marking: $marking", style = MaterialTheme.typography.bodySmall)
    detail.manufacturer?.let { Text("Manufacturer: $it") }
    detail.barcode?.let { Text("Barcode: $it", style = MaterialTheme.typography.bodySmall) }
    detail.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    detail.notes?.let { Text("Notes: $it", style = MaterialTheme.typography.bodySmall) }
    if (detail.results.isEmpty()) Text("Claude reported no listings for this search.")
    for (group in PART_GROUPS) {
        val listings = detail.results.filter { it.group == group }
        if (listings.isEmpty()) continue
        HorizontalDivider()
        Text(GROUP_LABELS[group] ?: group, style = MaterialTheme.typography.titleSmall)
        for (listing in listings) PartListingContent(listing, context)
    }
}

@Composable
private fun PartListingContent(listing: PartListing, context: Context) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(listing.title, style = MaterialTheme.typography.bodyMedium)
        Text(listing.merchant + " · " + checkedLabel(listing.checkedAt), style = MaterialTheme.typography.bodySmall)
        val price = if (listing.priceAmount != null && listing.priceCurrency != null)
            listing.priceAmount + " " + listing.priceCurrency else "Price not shown"
        Text("$price · condition: ${listing.condition}", style = MaterialTheme.typography.bodySmall)
        Text("Shipping: " + (listing.shipping ?: "not shown") + " · Availability: " + (listing.availability ?: "not shown"),
            style = MaterialTheme.typography.bodySmall)
        Text("Evidence: " + listing.matchEvidence, style = MaterialTheme.typography.bodySmall)
        Text("Uncertainty: " + listing.uncertainty, style = MaterialTheme.typography.bodySmall)
        val url = listing.url
        if (url != null) {
            TextButton(onClick = { openListing(context, url.toString()) }) { Text("Open listing at " + url.host) }
        } else {
            Text("Link withheld: not a public https address.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun openListing(context: Context, url: String) {
    // Re-checked at the point of use; only https links reach the browser.
    if (safeListingUrl(url) == null) return
    val uri = Uri.parse(url)
    if (uri.scheme != "https") return
    val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try { context.startActivity(intent) } catch (_: ActivityNotFoundException) { }
}
