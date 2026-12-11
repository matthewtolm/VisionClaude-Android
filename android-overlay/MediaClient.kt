package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Explicit photo upload; never starts the camera or records automatically. */
class MediaClient(baseUrl: String, private val token: String) {
    private val base = baseUrl.toHttpUrl()
    init {
        require(base.isHttps && base.username.isEmpty() && base.password.isEmpty())
        require(token.length >= 32)
    }
    private val http = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .callTimeout(30, TimeUnit.SECONDS).build()

    suspend fun upload(bitmap: Bitmap, brightness: Double = 1.0, contrast: Double = 1.0): UUID =
        withContext(Dispatchers.IO) {
            require(brightness in 0.25..3.0 && contrast in 0.25..3.0)
            require(bitmap.width.toLong() * bitmap.height <= 12_000_000)
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output))
            val bytes = output.toByteArray()
            require(bytes.size <= 8 * 1024 * 1024)
            val url = base.newBuilder().addPathSegment("photos")
                .addQueryParameter("brightness", brightness.toString())
                .addQueryParameter("contrast", contrast.toString()).build()
            val request = Request.Builder().url(url)
                .header("Authorization", "Bearer " + token)
                .post(bytes.toRequestBody("image/jpeg".toMediaType())).build()
            http.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Photo upload failed: HTTP " + response.code }
                UUID.fromString(JSONObject(checkNotNull(response.body).string()).getString("id"))
            }
        }
}
