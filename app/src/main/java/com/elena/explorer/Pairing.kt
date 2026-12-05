package com.elena.explorer

import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** Live status of the sharing server, read by the UI. */
object ServerState {
    val running = MutableStateFlow(false)
    val lanAddrs = MutableStateFlow<List<String>>(emptyList())
    val upnp = MutableStateFlow("Not started")
    val upnpOk = MutableStateFlow(false)
    val routerExtIp = MutableStateFlow<String?>(null)
    val webIp = MutableStateFlow<String?>(null)
    val cgnat = MutableStateFlow(false)
    val clients = MutableStateFlow(0)
    val error = MutableStateFlow<String?>(null)
    val retryUpnp = AtomicBoolean(false)

    /** Every "host:port" this phone can currently be reached at, best guess first. */
    fun addresses(): List<String> {
        val port = Prefs.port
        val out = LinkedHashSet<String>()
        lanAddrs.value.forEach { out += "$it:$port" }
        val d = Prefs.ddns.trim()
        if (d.isNotEmpty()) out += if (d.contains(":")) d else "$d:$port"
        routerExtIp.value?.let {
            if (!Net.isPrivateIp(it) && !Net.isCgnatIp(it)) out += "$it:$port"
        }
        webIp.value?.let { out += "$it:$port" }
        return out.toList()
    }
}

object Pairing {
    fun makeCode(): String {
        Tls.init(App.instance)
        val j = JSONObject()
            .put("v", 1)
            .put("id", Prefs.deviceId)
            .put("n", Prefs.deviceName)
            .put("t", Prefs.token)
            .put("f", Tls.fingerprint)
            .put("a", JSONArray(ServerState.addresses()))
        return "ELX1-" + Base64.encodeToString(
            j.toString().toByteArray(),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
    }

    fun parse(raw: String): Peer? {
        return try {
            val s = raw.filter { !it.isWhitespace() }.removePrefix("ELX1-")
            val txt = String(Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
            val j = JSONObject(txt)
            val a = j.optJSONArray("a") ?: JSONArray()
            Peer(
                id = j.getString("id"),
                name = j.optString("n", "Device"),
                token = j.getString("t"),
                fp = j.getString("f"),
                addrs = (0 until a.length()).map { a.getString(it) },
            )
        } catch (e: Exception) {
            null
        }
    }
}
