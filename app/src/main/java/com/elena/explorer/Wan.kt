package com.elena.explorer

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Internet address directory on Supabase. Only the device's internet IP and port are stored there
 * (never the pairing token). The server reads the IP from the request itself.
 */
object Wan {
    private const val URL = "https://iymtwfportqhexgymvsl.supabase.co"
    private const val KEY = "sb_publishable_blDMxiY0SMSCApi7_1Hbyw_2ug13F90"

    val status = kotlinx.coroutines.flow.MutableStateFlow("Off")

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    private class Cached(val hp: String?, val at: Long)
    private val cache = ConcurrentHashMap<String, Cached>()

    private fun rpc(fn: String, body: JSONObject): String? {
        val req = Request.Builder()
            .url("$URL/rest/v1/rpc/$fn")
            .header("apikey", KEY)
            .header("Authorization", "Bearer $KEY")
            .post(RequestBody.create("application/json".toMediaTypeOrNull(), body.toString()))
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            return r.body?.string()
        }
    }

    /** Tells Supabase where this device can be reached from the internet. */
    fun publish(): Boolean {
        return try {
            val port = if (Prefs.wanPort > 0) Prefs.wanPort else Prefs.port
            val out = rpc(
                "shadow_device_ping",
                JSONObject().put("p_id", Prefs.deviceId).put("p_name", Prefs.deviceName)
                    .put("p_port", port).put("p_secret", Prefs.wanSecret),
            )
            val j = JSONObject(out ?: "{}")
            status.value = "Published ${j.optString("ip")}:${j.optInt("port")}"
            true
        } catch (e: Exception) {
            status.value = "Could not publish (${e.message})"
            AppLog.add("wan", "publish failed: ${e.message}")
            false
        }
    }

    /** "ip:port" of a paired device from the directory, or null. Cached for a minute. */
    fun lookup(peerId: String): String? {
        val now = System.currentTimeMillis()
        cache[peerId]?.let { if (now - it.at < 60_000) return it.hp }
        return try {
            val out = rpc("shadow_device_lookup", JSONObject().put("p_id", peerId))
            val t = out?.trim()
            val hp = if (t.isNullOrEmpty() || t == "null") null else {
                val j = JSONObject(t)
                val ip = j.optString("ip")
                val port = j.optInt("port")
                if (ip.isNotEmpty() && port > 0) "$ip:$port" else null
            }
            cache[peerId] = Cached(hp, now)
            hp
        } catch (e: Exception) {
            null
        }
    }
}
