package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

class ClaudeChatClient(private val profile: ServerProfile, private val token: String) {
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(10, TimeUnit.SECONDS).build()

    private suspend fun request(path: String, text: String? = null): JSONObject = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(profile.baseUrl + path)
            .header("Authorization", "Bearer " + token)
        if (text != null) builder.post(JSONObject().put("text", text).toString()
            .toRequestBody("application/json".toMediaType()))
        client.newCall(builder.build()).execute().use { response ->
            check(response.isSuccessful) { "Claude gateway HTTP " + response.code }
            val bytes = response.peekBody(131073).bytes()
            check(bytes.size <= 131072)
            JSONObject(bytes.toString(Charsets.UTF_8))
        }
    }

    suspend fun ask(text: String): String {
        require(text.isNotBlank() && text.length <= 8000)
        val id = UUID.fromString(request("claude/messages", text).getString("id"))
        val deadline = SystemClock.elapsedRealtime() + 290000
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(1500)
            val result = request("claude/replies/" + id)
            when (result.getString("status")) {
                "completed" -> return result.getString("text").also { check(it.length <= 16000) }
                "pending" -> Unit
                else -> error("Invalid Claude response")
            }
        }
        error("Claude response timed out")
    }
}
