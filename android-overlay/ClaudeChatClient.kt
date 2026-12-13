package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

data class ClaudeActiveSession(val ready: Boolean, val name: String?)
data class ClaudeBudgetWindow(val window: String, val requests: Int, val requestLimit: Int,
                              val images: Int, val imageLimit: Int)
data class ClaudeUsageStatus(val suspended: Boolean, val reason: String?, val reportedResetAt: String?,
                             val persistentBudget: Boolean, val windows: List<ClaudeBudgetWindow>)

class ClaudeChatClient(private val profile: ServerProfile, private val token: String) {
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(10, TimeUnit.SECONDS).build()

    private suspend fun request(path: String, text: String? = null, acknowledge: Boolean = false): JSONObject = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(profile.baseUrl + path)
            .header("Authorization", "Bearer " + token)
        if (acknowledge) builder.post("{}".toRequestBody("application/json".toMediaType()))
        else if (text != null) builder.post(JSONObject().put("text", text).toString()
            .toRequestBody("application/json".toMediaType()))
        client.newCall(builder.build()).execute().use { response ->
            check(response.isSuccessful) { "Claude gateway HTTP " + response.code }
            val bytes = response.peekBody(131073).bytes()
            check(bytes.size <= 131072)
            JSONObject(bytes.toString(Charsets.UTF_8))
        }
    }

    suspend fun usageSuspended(): Boolean = usageStatus().suspended

    /** Strictly validated usage status. Local counts are admission limits, not provider quota. */
    suspend fun usageStatus(): ClaudeUsageStatus {
        val result = request("claude/usage")
        val suspended = result.get("suspended")
        check(suspended is Boolean)
        check(result.get("billing_verified") == false)
        check(result.has("remaining_percent") && result.isNull("remaining_percent"))
        check(result.has("reset_at") && result.isNull("reset_at"))
        val reason = if (result.has("suspension_reason") && !result.isNull("suspension_reason"))
            result.getString("suspension_reason") else null
        check(reason == null || reason in setOf("operator", "provider_exhausted", "invalid_state"))
        val resetAt = if (result.has("suspension_reset_at") && !result.isNull("suspension_reset_at"))
            result.getString("suspension_reset_at").take(64) else null
        val windows = mutableListOf<ClaudeBudgetWindow>()
        var persistent = false
        if (result.has("local_budget") && !result.isNull("local_budget")) {
            val budget = result.getJSONObject("local_budget")
            persistent = budget.getBoolean("persistent")
            val list = budget.getJSONArray("windows")
            check(list.length() == 3)
            for (index in 0 until list.length()) {
                val window = list.getJSONObject(index)
                windows += ClaudeBudgetWindow(window.getString("window"), window.getInt("requests"),
                    window.getInt("request_limit"), window.getInt("images"), window.getInt("image_limit"))
            }
        }
        return ClaudeUsageStatus(suspended, reason, resetAt, persistent, windows)
    }

    suspend fun activeSession(): ClaudeActiveSession {
        val result = request("claude/active-session")
        val ready = result.get("ready")
        check(ready is Boolean && result.has("active_session"))
        val name = if (result.isNull("active_session")) null else result.get("active_session")
        check(name == null || (ready && name is String && name.matches(Regex("[A-Za-z0-9_-]{1,64}"))))
        return ClaudeActiveSession(ready, name as String?)
    }

    suspend fun sessions(): List<String> {
        val array = request("claude/sessions").getJSONArray("sessions")
        check(array.length() <= 1000)
        val names = (0 until array.length()).map { index ->
            val name = array.get(index)
            check(name is String && name.matches(Regex("[A-Za-z0-9_-]{1,64}")))
            name
        }
        check(names.distinct().size == names.size)
        return names.sorted()
    }

    suspend fun askImage(text: String, jpeg: ByteArray): String {
        require(text.isNotBlank() && text.length <= 1000 && jpeg.size in 1..1048576)
        val id = withContext(Dispatchers.IO) {
            val url = (profile.baseUrl + "claude/vision").toHttpUrl().newBuilder().addQueryParameter("text", text).build()
            val req = Request.Builder().url(url).header("Authorization", "Bearer " + token)
                .post(jpeg.toRequestBody("image/jpeg".toMediaType())).build()
            client.newCall(req).execute().use { response ->
                check(response.isSuccessful)
                val bytes = response.peekBody(8193).bytes()
                check(bytes.size <= 8192)
                UUID.fromString(JSONObject(bytes.toString(Charsets.UTF_8)).getString("id"))
            }
        }
        return awaitReply(id)
    }

    suspend fun ask(text: String): String {
        require(text.isNotBlank() && text.length <= 8000)
        val id = UUID.fromString(request("claude/messages", text).getString("id"))
        return awaitReply(id)
    }

    private suspend fun awaitReply(id: UUID): String {
        val deadline = SystemClock.elapsedRealtime() + 290000
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(1500)
            val result = request("claude/replies/" + id)
            when (result.getString("status")) {
                "completed" -> {
                    val answer = result.getString("text")
                    check(answer.length <= 16000)
                    try {
                        request("claude/replies/" + id + "/ack", acknowledge = true)
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { /* Receipt failure must not discard a valid answer. */ }
                    return answer
                }
                "pending" -> Unit
                else -> error("Invalid Claude response")
            }
        }
        error("Claude response timed out")
    }
}
