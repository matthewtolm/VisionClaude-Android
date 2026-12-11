package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object ServerConnectionTest {
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .callTimeout(10, TimeUnit.SECONDS).build()

    suspend fun check(profile: ServerProfile, token: String): String = withContext(Dispatchers.IO) {
        val start = SystemClock.elapsedRealtime()
        val request = Request.Builder().url(profile.baseUrl + "capabilities")
            .header("Authorization", "Bearer " + token).build()
        try {
            client.newCall(request).execute().use { response ->
                when (response.code) {
                    401, 403 -> "Authentication rejected"
                    404 -> "Server reachable, but compatibility endpoint missing"
                    503 -> "Server unavailable or token not configured"
                    200 -> {
                        val body = response.peekBody(8193).bytes()
                        if (body.size > 8192) return@use "Invalid server response"
                        val data = JSONObject(body.toString(Charsets.UTF_8))
                        if (data.optString("service") != "visionclaude-media" || data.optInt("api_version") != 1)
                            "Incompatible server"
                        else "Authenticated · API v1 · ${SystemClock.elapsedRealtime() - start} ms"
                    }
                    else -> "Server returned HTTP ${response.code}"
                }
            }
        } catch (e: javax.net.ssl.SSLException) {
            "TLS certificate or connection error"
        } catch (e: java.io.IOException) {
            "Unable to reach server or request timed out"
        } catch (e: org.json.JSONException) {
            "Invalid server response"
        }
    }
}
