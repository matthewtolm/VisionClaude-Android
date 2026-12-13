package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Match groups in display order. */
val PART_GROUPS = listOf("exact_match", "documented_cross_reference", "visual_candidate")

data class PartSetSummary(
    val id: UUID, val createdAt: String, val label: String, val resultCount: Int,
    val exactCount: Int, val crossReferenceCount: Int, val visualCount: Int
)

data class PartListing(
    val group: String, val title: String, val merchant: String,
    /** Null when the stored URL fails the https/public-host check; the UI then shows no link. */
    val url: HttpUrl?,
    val priceAmount: String?, val priceCurrency: String?, val condition: String,
    val shipping: String?, val availability: String?, val checkedAt: String,
    val matchEvidence: String, val uncertainty: String
)

data class PartSetDetail(
    val id: UUID, val createdAt: String,
    val markings: List<String>, val partNumbers: List<String>,
    val manufacturer: String?, val barcode: String?, val description: String?,
    val notes: String?, val results: List<PartListing>
)

/**
 * Part-search result sets stored on the remote server. Read-only display data from Claude's web
 * research; never a Claude request, never a purchase. Listing URLs are only ever opened by the user.
 */
class PartsClient(profile: ServerProfile, private val token: String) {
    private val origin = profile.baseUrl.toHttpUrl().also { require(it.isHttps) }
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()

    private suspend fun call(builder: Request.Builder): JSONObject = withContext(Dispatchers.IO) {
        client.newCall(builder.header("Authorization", "Bearer " + token).build()).execute().use { response ->
            check(response.isSuccessful) { "Parts HTTP " + response.code }
            val bytes = response.peekBody(1048577).bytes()
            check(bytes.size <= 1048576)
            JSONObject(bytes.toString(Charsets.UTF_8))
        }
    }

    suspend fun list(): List<PartSetSummary> {
        val json = call(Request.Builder().url(origin.newBuilder().addPathSegment("parts").build()))
        val rows = json.getJSONArray("sets")
        check(rows.length() <= 200)
        return (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            val groups = row.optJSONObject("groups")
            PartSetSummary(UUID.fromString(row.getString("id")), row.optString("created_at"),
                row.optString("label").take(120), row.optInt("result_count", 0),
                groups?.optInt("exact_match", 0) ?: 0, groups?.optInt("documented_cross_reference", 0) ?: 0,
                groups?.optInt("visual_candidate", 0) ?: 0)
        }
    }

    suspend fun get(id: UUID): PartSetDetail {
        val json = call(Request.Builder().url(origin.newBuilder().addPathSegment("parts")
            .addPathSegment(id.toString()).build()))
        val set = json.getJSONObject("set")
        check(set.getString("id") == id.toString())
        val query = set.getJSONObject("query")
        val markingRows = query.optJSONArray("markings")
        val markings = if (markingRows == null) emptyList() else (0 until minOf(markingRows.length(), 20)).map { index ->
            val marking = markingRows.getJSONObject(index)
            val text = marking.optString("text").take(200)
            val uncertain = marking.optJSONArray("uncertain_characters")
            if (uncertain == null || uncertain.length() == 0) text
            else text + "  (unsure: " + (0 until minOf(uncertain.length(), 32)).joinToString(", ") { i ->
                val item = uncertain.getJSONObject(i)
                val position = item.optInt("index", -1)
                val character = if (position in text.indices) text[position].toString() else "?"
                "'$character' could be " + item.optString("alternatives").take(16)
            } + ")"
        }
        val numberRows = query.optJSONArray("part_numbers")
        val partNumbers = if (numberRows == null) emptyList() else
            (0 until minOf(numberRows.length(), 20)).map { numberRows.getString(it).take(64) }
        val rows = set.getJSONArray("results")
        check(rows.length() <= 30)
        val results = (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            val price = row.optJSONObject("price")
            PartListing(
                group = row.getString("group"), title = row.getString("title").take(300),
                merchant = row.getString("merchant").take(128), url = safeListingUrl(row.optString("url")),
                priceAmount = price?.optString("amount")?.takeIf { it.isNotEmpty() },
                priceCurrency = price?.optString("currency")?.takeIf { it.isNotEmpty() },
                condition = row.optString("condition", "unknown"),
                shipping = nullable(row, "shipping", 300), availability = nullable(row, "availability", 200),
                checkedAt = row.optString("checked_at"),
                matchEvidence = row.optString("match_evidence").take(1000),
                uncertainty = row.optString("uncertainty").take(1000)
            )
        }
        return PartSetDetail(id, set.optString("created_at"), markings, partNumbers,
            nullable(query, "manufacturer", 128), nullable(query, "barcode", 128),
            nullable(query, "description", 1000), nullable(set, "notes", 4000), results)
    }

    /** Caller must have obtained explicit user confirmation. */
    suspend fun delete(id: UUID) {
        val url = origin.newBuilder().addPathSegment("parts").addPathSegment(id.toString())
            .addQueryParameter("confirm", "true").build()
        val json = call(Request.Builder().url(url).delete())
        check(json.optBoolean("deleted", false))
    }

    private fun nullable(parent: JSONObject, key: String, max: Int): String? =
        if (!parent.has(key) || parent.isNull(key)) null else parent.optString(key).take(max).ifEmpty { null }
}

private val BLOCKED_HOST_SUFFIXES = listOf(".localhost", ".local", ".internal", ".localdomain", ".home.arpa", ".lan",
    ".intranet", ".corp", ".private")

/** Defence in depth: only https links to public hostnames without credentials or ports are openable. */
fun safeListingUrl(raw: String): HttpUrl? {
    if (raw.isEmpty() || raw.length > 2048 || !raw.startsWith("https://")) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    val host = url.host.lowercase().trimEnd('.')
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() || url.port != 443) return null
    if (raw.substringAfter("https://").substringBefore('/').contains('@')) return null
    if (host == "localhost" || !host.contains('.') || BLOCKED_HOST_SUFFIXES.any { host.endsWith(it) }) return null
    if (host.contains(':') || host.substringAfterLast('.').all { it.isDigit() }) return null
    return url
}
