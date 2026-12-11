package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

data class GallerySegment(val id: UUID, val bytes: Long)
data class GalleryRecording(val id: UUID, val status: String, val updatedMs: Long, val segments: List<GallerySegment>)
data class GalleryPage(val recordings: List<GalleryRecording>, val nextOffset: Int?)

class RecordingGalleryClient(profile: ServerProfile, private val token: String) {
    private val origin = profile.baseUrl.toHttpUrl().also { require(it.isHttps) }
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(20, TimeUnit.SECONDS).build()

    suspend fun list(offset: Int = 0): GalleryPage = withContext(Dispatchers.IO) {
        val url = origin.newBuilder().addPathSegment("recordings")
            .addQueryParameter("limit", "20").addQueryParameter("offset", offset.toString()).build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer " + token).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Recording list unavailable" }
            val bytes = response.peekBody(4194305).bytes()
            check(bytes.size <= 4194304)
            val json = JSONObject(bytes.toString(Charsets.UTF_8))
            val rows = json.getJSONArray("recordings")
            val recordings = (0 until rows.length()).map { i ->
                val row = rows.getJSONObject(i)
                val segments = row.getJSONArray("segments")
                GalleryRecording(UUID.fromString(row.getString("id")), row.getString("status"),
                    row.getLong("updated_ms"), (0 until segments.length()).map { j ->
                        val segment = segments.getJSONObject(j)
                        GallerySegment(UUID.fromString(segment.getString("id")), segment.getLong("bytes"))
                    })
            }
            GalleryPage(recordings, if (json.isNull("next_offset")) null else json.getInt("next_offset"))
        }
    }

    suspend fun merge(id: UUID): UUID = withContext(Dispatchers.IO) {
        val url = origin.newBuilder().addPathSegment("recordings")
            .addPathSegment(id.toString()).addPathSegment("merge").build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer " + token)
            .post(ByteArray(0).toRequestBody()).build()
        val mergeClient = client.newBuilder().callTimeout(40, TimeUnit.MINUTES)
            .readTimeout(40, TimeUnit.MINUTES).retryOnConnectionFailure(false).build()
        mergeClient.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Merge failed (HTTP " + response.code + ")" }
            val bytes = response.peekBody(8193).bytes()
            check(bytes.size <= 8192)
            UUID.fromString(JSONObject(bytes.toString(Charsets.UTF_8)).getString("id"))
        }
    }

    suspend fun thumbnail(id: UUID): android.graphics.Bitmap? = withContext(Dispatchers.IO) {
        val url = origin.newBuilder().addPathSegment("videos").addPathSegment(id.toString())
            .addPathSegment("thumbnail").build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer " + token).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful || response.body?.contentType()?.toString()?.substringBefore(";") != "image/jpeg")
                return@withContext null
            val bytes = response.peekBody(262145).bytes()
            if (bytes.size > 262144) return@withContext null
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth !in 1..320 || bounds.outHeight !in 1..180) return@withContext null
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    }

    suspend fun storage(): String = withContext(Dispatchers.IO) {
        val url = origin.newBuilder().addPathSegment("storage").build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer " + token).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful)
            val bytes = response.peekBody(8193).bytes()
            check(bytes.size <= 8192)
            val data = JSONObject(bytes.toString(Charsets.UTF_8))
            fun gib(key: String) = String.format(java.util.Locale.US, "%.2f", data.getLong(key) / 1073741824.0)
            "Server disk: " + gib("free_bytes") + " / " + gib("capacity_bytes") +
                " GiB free\nTracked merged copies: " + data.getInt("merged_count") +
                " (" + gib("merged_bytes") + " GiB)"
        }
    }

    suspend fun cleanupMerged(): Int = withContext(Dispatchers.IO) {
        val url = origin.newBuilder().addPathSegment("storage").addPathSegment("cleanup-merged")
            .addQueryParameter("confirm", "true").build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer " + token)
            .post(ByteArray(0).toRequestBody()).build()
        client.newBuilder().retryOnConnectionFailure(false).build().newCall(request).execute().use { response ->
            check(response.isSuccessful)
            val bytes = response.peekBody(8193).bytes()
            check(bytes.size <= 8192)
            JSONObject(bytes.toString(Charsets.UTF_8)).getInt("removed")
        }
    }

    suspend fun deleteRecording(id: UUID): Unit = withContext(Dispatchers.IO) {
        val url = origin.newBuilder().addPathSegment("recordings").addPathSegment(id.toString())
            .addQueryParameter("confirm", "true").build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer " + token).delete().build()
        client.newBuilder().retryOnConnectionFailure(false).build().newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Deletion failed (HTTP " + response.code + ")" }
        }
    }
}
