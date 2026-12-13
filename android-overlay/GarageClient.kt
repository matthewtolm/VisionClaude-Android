package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/** A stored value with its origin: user, camera_observed, document or decoded. */
data class GarageValue(val value: String, val source: String)

data class GarageSummary(
    val id: UUID, val name: String, val category: String,
    val make: GarageValue?, val model: GarageValue?, val year: GarageValue?, val active: Boolean
)

data class GarageDetail(
    val id: UUID, val name: String, val category: String, val active: Boolean,
    /** Ordered label -> value pairs for display; unknown fields are omitted. */
    val fields: List<Pair<String, GarageValue>>,
    val vin: String?, val vinCheck: String?, val modelYearCandidates: List<Int>,
    val notes: String?, val repairCount: Int
)

/** Garage profiles stored on the remote server. Local profile data only; never a Claude request. */
class GarageClient(profile: ServerProfile, private val token: String) {
    private val origin = profile.baseUrl.toHttpUrl().also { require(it.isHttps) }
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()

    private suspend fun call(builder: Request.Builder): JSONObject = withContext(Dispatchers.IO) {
        client.newCall(builder.header("Authorization", "Bearer " + token).build()).execute().use { response ->
            check(response.isSuccessful) { "Garage HTTP " + response.code }
            val bytes = response.peekBody(1048577).bytes()
            check(bytes.size <= 1048576)
            JSONObject(bytes.toString(Charsets.UTF_8))
        }
    }

    suspend fun list(): List<GarageSummary> {
        val json = call(Request.Builder().url(origin.newBuilder().addPathSegment("garage").build()))
        val rows = json.getJSONArray("profiles")
        check(rows.length() <= 500)
        return (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            GarageSummary(UUID.fromString(row.getString("id")), row.getString("name"), row.getString("category"),
                sourced(row, "make"), sourced(row, "model"), sourced(row, "year"), row.optBoolean("active", false))
        }
    }

    suspend fun get(id: UUID): GarageDetail {
        val json = call(Request.Builder().url(origin.newBuilder().addPathSegment("garage")
            .addPathSegment(id.toString()).build()))
        val profile = json.getJSONObject("profile")
        check(profile.getString("id") == id.toString())
        val fields = mutableListOf<Pair<String, GarageValue>>()
        val identity = profile.optJSONObject("identity")
        var vin: String? = null
        if (identity != null) {
            sourced(identity, "vin")?.let { vin = it.value; fields += "VIN" to it }
            sourced(identity, "serial")?.let { fields += "Serial" to it }
            sourced(identity, "manual_identity")?.let { fields += "Identity" to it }
        }
        for ((key, label) in listOf("make" to "Make", "model" to "Model", "year" to "Year", "market" to "Market",
            "trim" to "Trim", "engine" to "Engine", "transmission" to "Transmission",
            "drivetrain" to "Drivetrain", "fuel" to "Fuel")) {
            sourced(profile, key)?.let { fields += label to it }
        }
        val inspection = json.optJSONObject("vin_inspection")
        val vinCheck = inspection?.optJSONObject("check_digit")?.optString("status")?.takeIf { it.isNotEmpty() }
        val years = inspection?.optJSONObject("model_year")?.optJSONArray("candidates")
        val candidates = if (years == null) emptyList() else (0 until years.length()).map { years.getInt(it) }
        val notes = if (profile.has("notes") && !profile.isNull("notes")) profile.getString("notes") else null
        val repairs = profile.optJSONArray("repair_history")?.length() ?: 0
        return GarageDetail(id, profile.getString("name"), profile.getString("category"), json.getBoolean("active"),
            fields, vin, vinCheck, candidates, notes, repairs)
    }

    suspend fun setActive(id: UUID?) {
        val body = JSONObject().put("id", id?.toString() ?: JSONObject.NULL).toString()
            .toRequestBody("application/json".toMediaType())
        val json = call(Request.Builder().url(origin.newBuilder().addPathSegment("garage")
            .addPathSegment("active").build()).post(body))
        check(json.isNull("active_id") == (id == null))
    }

    /** Caller must have obtained explicit user confirmation. */
    suspend fun delete(id: UUID) {
        val url = origin.newBuilder().addPathSegment("garage").addPathSegment(id.toString())
            .addQueryParameter("confirm", "true").build()
        val json = call(Request.Builder().url(url).delete())
        check(json.optBoolean("deleted", false))
    }

    private fun sourced(parent: JSONObject, key: String): GarageValue? {
        if (!parent.has(key) || parent.isNull(key)) return null
        val item = parent.optJSONObject(key) ?: return null
        if (!item.has("value") || item.isNull("value")) return null
        return GarageValue(item.get("value").toString().take(500), item.optString("source", "unknown"))
    }
}
