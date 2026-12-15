package com.elena.explorer

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID

/** VR goggles view: the app is shown twice side by side in landscape (left mirrors right). */
data class VrCfg(
    val on: Boolean = false,
    /** Height of each view as % of the screen height. */
    val size: Int = 90,
    /** Width of each view as % of its height (56 = 9:16). */
    val width: Int = 56,
    /** Content zoom in %. */
    val zoom: Int = 100,
    /** dp; positive moves the two views closer to the centre. */
    val eye: Int = 0,
    /** dp; moves both views up (negative) or down (positive). */
    val y: Int = 0,
    val border: Boolean = true,
    /** dp; moves both views left (negative) or right (positive). */
    val x: Int = 0,
)

object Prefs {
    private lateinit var sp: SharedPreferences

    val vr = MutableStateFlow(VrCfg())

    fun setVr(c: VrCfg) {
        sp.edit()
            .putBoolean("vr_on", c.on).putInt("vr_size", c.size).putInt("vr_width", c.width)
            .putInt("vr_zoom", c.zoom).putInt("vr_eye", c.eye).putInt("vr_y", c.y)
            .putBoolean("vr_border", c.border).putInt("vr_x", c.x).apply()
        vr.value = c
    }

    private fun loadVr(): VrCfg {
        val d = VrCfg()
        return VrCfg(
            sp.getBoolean("vr_on", d.on), sp.getInt("vr_size", d.size), sp.getInt("vr_width", d.width),
            sp.getInt("vr_zoom", d.zoom), sp.getInt("vr_eye", d.eye), sp.getInt("vr_y", d.y),
            sp.getBoolean("vr_border", d.border), sp.getInt("vr_x", d.x),
        )
    }

    /** Whether the user wants this phone to be reachable by other phones. */
    val sharing = MutableStateFlow(false)
    val peers = MutableStateFlow<List<Peer>>(emptyList())

    fun init(c: Context) {
        sp = c.getSharedPreferences("elena_explorer", Context.MODE_PRIVATE)
        sharing.value = sp.getBoolean("sharing", false)
        peers.value = loadPeers()
        vr.value = loadVr()
    }

    val deviceId: String
        get() = sp.getString("id", null) ?: UUID.randomUUID().toString().also {
            sp.edit().putString("id", it).apply()
        }

    var deviceName: String
        get() = sp.getString("name", null) ?: (Build.MODEL ?: "Android")
        set(v) {
            sp.edit().putString("name", v.trim().ifEmpty { "Android" }).apply()
        }

    val token: String
        get() = sp.getString("token", null) ?: genToken().also {
            sp.edit().putString("token", it).apply()
        }

    fun regenerateToken() {
        sp.edit().putString("token", genToken()).apply()
    }

    private fun genToken(): String {
        val b = ByteArray(32)
        SecureRandom().nextBytes(b)
        return Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    var port: Int
        get() = sp.getInt("port", 8443)
        set(v) {
            sp.edit().putInt("port", v).apply()
        }

    var upnp: Boolean
        get() = sp.getBoolean("upnp", true)
        set(v) {
            sp.edit().putBoolean("upnp", v).apply()
        }

    var readOnly: Boolean
        get() = sp.getBoolean("ro", false)
        set(v) {
            sp.edit().putBoolean("ro", v).apply()
        }

    var autoStart: Boolean
        get() = sp.getBoolean("autostart", true)
        set(v) {
            sp.edit().putBoolean("autostart", v).apply()
        }

    var ddns: String
        get() = sp.getString("ddns", "") ?: ""
        set(v) {
            sp.edit().putString("ddns", v.trim()).apply()
        }

    var keypadOn: Boolean
        get() = sp.getBoolean("keypad", true)
        set(v) {
            sp.edit().putBoolean("keypad", v).apply()
        }

    var keymapJson: String?
        get() = sp.getString("keymap", null)
        set(v) {
            sp.edit().putString("keymap", v).apply()
        }

    var keymapVer: Int
        get() = sp.getInt("keymap_v", 1)
        set(v) {
            sp.edit().putInt("keymap_v", v).apply()
        }

    fun navKey(name: String): Int = sp.getInt("nkey_$name", 0)

    fun setNavKey(name: String, code: Int) {
        sp.edit().putInt("nkey_$name", code).apply()
    }

    fun clearNavKey(name: String) {
        sp.edit().remove("nkey_$name").apply()
    }

    fun setSharing(v: Boolean) {
        sp.edit().putBoolean("sharing", v).apply()
        sharing.value = v
    }

    // ---- peers ----

    private fun loadPeers(): List<Peer> {
        val s = sp.getString("peers", null) ?: return emptyList()
        return try {
            val arr = JSONArray(s)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                val a = o.optJSONArray("a") ?: JSONArray()
                Peer(
                    o.getString("id"), o.getString("n"), o.getString("t"), o.getString("f"),
                    (0 until a.length()).map { i -> a.getString(i) },
                    o.optBoolean("s", true),
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun persistPeers(list: List<Peer>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(
                JSONObject().put("id", p.id).put("n", p.name).put("t", p.token).put("f", p.fp)
                    .put("a", JSONArray(p.addrs)).put("s", p.share),
            )
        }
        sp.edit().putString("peers", arr.toString()).apply()
        peers.value = list
    }

    @Synchronized
    fun savePeer(p: Peer) {
        val l = peers.value.filter { it.id != p.id } + p
        persistPeers(l)
    }

    @Synchronized
    fun removePeer(id: String) {
        persistPeers(peers.value.filter { it.id != id })
    }

    @Synchronized
    fun updatePeerAddrs(id: String, addrs: List<String>) {
        val cur = peers.value.firstOrNull { it.id == id } ?: return
        if (cur.addrs == addrs) return
        persistPeers(peers.value.map { if (it.id == id) it.copy(addrs = addrs) else it })
    }

    @Synchronized
    fun setPeerShare(id: String, on: Boolean) {
        persistPeers(peers.value.map { if (it.id == id) it.copy(share = on) else it })
    }

    /** Devices that were already told about this phone (so they list it too). */
    fun isIntroduced(id: String): Boolean = sp.getStringSet("introduced", emptySet())?.contains(id) == true

    @Synchronized
    fun markIntroduced(id: String) {
        val cur = HashSet(sp.getStringSet("introduced", emptySet()) ?: emptySet())
        if (cur.add(id)) sp.edit().putStringSet("introduced", cur).apply()
    }

    @Synchronized
    fun renamePeer(id: String, name: String) {
        persistPeers(peers.value.map { if (it.id == id) it.copy(name = name) else it })
    }
}
