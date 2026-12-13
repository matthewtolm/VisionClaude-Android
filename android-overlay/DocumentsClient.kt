package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Gateway limit for one PDF upload. */
const val MAX_DOCUMENT_BYTES = 200L * 1024 * 1024

data class DocumentSummary(
    val id: UUID, val title: String, val revision: String?, val language: String?,
    val garageProfileId: UUID?, val bytes: Long, val status: String, val reason: String?,
    val pagesTotal: Int?, val pagesDone: Int, val pagesNeedingOcr: Int
)

data class DocumentList(val documents: List<DocumentSummary>, val quotaBytes: Long, val usedBytes: Long)

/** Thrown with the gateway status so the UI can explain 413/415/429/507 without parsing messages. */
class DocumentHttpException(val code: Int) : IOException("Documents HTTP $code")

/** PDF document library on the remote server. Local storage only; never a Claude request. */
class DocumentsClient(profile: ServerProfile, private val token: String) {
    private val origin = profile.baseUrl.toHttpUrl().also { require(it.isHttps) }
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
    private val uploadClient = client.newBuilder().callTimeout(30, TimeUnit.MINUTES)
        .writeTimeout(2, TimeUnit.MINUTES).readTimeout(2, TimeUnit.MINUTES).build()

    private suspend fun call(builder: Request.Builder, http: OkHttpClient = client): JSONObject = withContext(Dispatchers.IO) {
        http.newCall(builder.header("Authorization", "Bearer " + token).build()).execute().use { response ->
            if (!response.isSuccessful) throw DocumentHttpException(response.code)
            val bytes = response.peekBody(4194305).bytes()
            check(bytes.size <= 4194304)
            JSONObject(bytes.toString(Charsets.UTF_8))
        }
    }

    private fun documents() = origin.newBuilder().addPathSegment("documents")

    suspend fun list(): DocumentList {
        val json = call(Request.Builder().url(documents().build()))
        val rows = json.getJSONArray("documents")
        check(rows.length() <= 1000)
        return DocumentList((0 until rows.length()).map { parse(rows.getJSONObject(it)) },
            json.optLong("quota_bytes", 0), json.optLong("used_bytes", 0))
    }

    suspend fun get(id: UUID): DocumentSummary {
        val document = parse(call(Request.Builder().url(documents().addPathSegment(id.toString()).build())))
        check(document.id == id)
        return document
    }

    /**
     * Streams a PDF chosen through the Storage Access Framework. [size] is the provider-reported size
     * (or -1 when unknown); [onProgress] receives bytes sent. The server checks the %PDF- header,
     * the 200 MiB limit, the storage quota and its disk reserve.
     */
    suspend fun upload(
        resolver: ContentResolver, uri: Uri, size: Long, title: String, language: String?,
        revision: String?, garageProfileId: UUID?, onProgress: (Long) -> Unit
    ): DocumentSummary {
        require(size <= MAX_DOCUMENT_BYTES)
        val url = documents().addQueryParameter("title", title)
            .apply {
                if (!language.isNullOrBlank()) addQueryParameter("language", language)
                if (!revision.isNullOrBlank()) addQueryParameter("revision", revision)
                if (garageProfileId != null) addQueryParameter("garage_profile_id", garageProfileId.toString())
            }.build()
        val body = object : RequestBody() {
            override fun contentType(): MediaType = "application/pdf".toMediaType()
            override fun contentLength(): Long = size
            override fun writeTo(sink: BufferedSink) {
                val input = resolver.openInputStream(uri) ?: throw IOException("Unreadable document")
                input.use { stream ->
                    val buffer = ByteArray(65536)
                    var sent = 0L
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        sent += read
                        if (sent > MAX_DOCUMENT_BYTES || (size >= 0 && sent > size)) throw IOException("Document too large")
                        sink.write(buffer, 0, read)
                        onProgress(sent)
                    }
                    if (size >= 0 && sent != size) throw IOException("Document changed while uploading")
                }
            }
        }
        return parse(call(Request.Builder().url(url).post(body), uploadClient))
    }

    /** Caller must have obtained explicit user confirmation. */
    suspend fun delete(id: UUID) {
        val url = documents().addPathSegment(id.toString()).addQueryParameter("confirm", "true").build()
        check(call(Request.Builder().url(url).delete()).optBoolean("deleted", false))
    }

    private fun parse(row: JSONObject): DocumentSummary {
        fun text(key: String, max: Int) = if (row.has(key) && !row.isNull(key)) row.getString(key).take(max) else null
        fun count(key: String) = if (row.has(key) && !row.isNull(key)) row.getInt(key) else null
        return DocumentSummary(
            UUID.fromString(row.getString("id")), row.getString("title").take(200), text("revision", 64),
            text("language", 35), text("garage_profile_id", 36)?.let { UUID.fromString(it) },
            row.optLong("bytes", 0), row.getString("status"), text("reason", 64),
            count("pages_total"), count("pages_done") ?: 0, count("pages_needing_ocr") ?: 0
        )
    }
}
