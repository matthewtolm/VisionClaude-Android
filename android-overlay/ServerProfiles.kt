package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ServerProfile(val id: String, val name: String, val baseUrl: String)

/** Main-thread settings store. Credentials must be stored separately per profile. */
class ServerProfiles(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("visionclaude_servers", Context.MODE_PRIVATE)

    fun list(): List<ServerProfile> {
        val array = JSONArray(prefs.getString("profiles", "[]") ?: "[]")
        return (0 until array.length()).map {
            val item = array.getJSONObject(it)
            ServerProfile(item.getString("id"), item.getString("name"), item.getString("url"))
        }
    }

    fun selected(): ServerProfile? = list().firstOrNull { it.id == prefs.getString("selected", null) }

    fun add(name: String, address: String): ServerProfile {
        require(name.isNotBlank() && name.length <= 80)
        val url = address.trim().toHttpUrl()
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty())
        require(url.encodedPath == "/" && url.query == null && url.fragment == null)
        val profile = ServerProfile(UUID.randomUUID().toString(), name.trim(), url.toString())
        val profiles = list() + profile
        save(profiles, selected()?.id ?: profile.id)
        return profile
    }

    fun select(id: String) {
        val profiles = list()
        require(profiles.any { it.id == id })
        save(profiles, id)
    }

    fun remove(id: String) {
        val profiles = list().filterNot { it.id == id }
        save(profiles, selected()?.id?.takeIf { it != id })
    }

    private fun save(profiles: List<ServerProfile>, selected: String?) {
        val array = JSONArray()
        profiles.forEach { array.put(JSONObject().put("id", it.id).put("name", it.name).put("url", it.baseUrl)) }
        prefs.edit().putString("profiles", array.toString()).putString("selected", selected).apply()
    }
}
