package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

class VideoDownloader(baseUrl: String, private val token: String) {
    private val origin = baseUrl.toHttpUrl().also {
        require(it.isHttps && it.username.isEmpty() && it.password.isEmpty())
        require(it.encodedPath == "/" && it.query == null && it.fragment == null)
        require(token.length >= 32)
    }
    private val client = OkHttpClient.Builder().followRedirects(false)
        .followSslRedirects(false).callTimeout(10, TimeUnit.MINUTES).build()
    private val maxBytes = 536870912L

    suspend fun downloadToGallery(context: Context, id: UUID): Uri = withContext(Dispatchers.IO) {
        val temp = File.createTempFile("visionclaude-", ".mp4", context.cacheDir)
        try {
            val url = origin.newBuilder().addPathSegment("videos").addPathSegment(id.toString()).build()
            val request = Request.Builder().url(url).header("Authorization", "Bearer " + token).build()
            client.newCall(request).execute().use { response ->
                check(response.isSuccessful)
                val body = checkNotNull(response.body)
                check(body.contentType()?.toString()?.substringBefore(";") == "video/mp4")
                val expected = body.contentLength()
                check(expected == -1L || expected in 1..maxBytes)
                var total = 0L
                body.byteStream().use { input ->
                    temp.outputStream().use { output ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            check(total <= maxBytes)
                            output.write(buffer, 0, count)
                        }
                    }
                }
                check(total > 0 && (expected == -1L || total == expected))
            }
            ensureActive()
            GalleryVideoSaver.save(context, temp)
        } finally {
            temp.delete()
        }
    }
}
