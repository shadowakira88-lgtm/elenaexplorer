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

/**
 * VR goggles view: the app is shown twice side by side in landscape (left mirrors right).
 * The calibration set is the same, in the same order, as in the other Elena apps.
 */
data class VrCfg(
    val on: Boolean = false,
    /** px; positive moves the two views closer to the centre. */
    val eye: Int = 0,
    /** px; moves both views down (positive) or up (negative). */
    val v: Int = 0,
    /** px; moves both views right (positive) or left (negative). */
    val h: Int = 0,
    /** UI size in %. */
    val ui: Int = 100,
    /** System zoom (both eyes) in %. */
    val sys: Int = 100,
    /** View resize: size of the frame of each eye in %, both sides. */
    val boxW: Int = 100,
    /** View resize: % trimmed from the left / right edge of the frame. */
    val cutL: Int = 0,
    val cutR: Int = 0,
    val boxH: Int = 100,
    /** View resize: % trimmed from the top / bottom edge of the frame. */
    val cutT: Int = 0,
    val cutB: Int = 0,
    /** Per-eye calibration, px. */
    val lx: Int = 0,
    val ly: Int = 0,
    val rx: Int = 0,
    val ry: Int = 0,
    /** Extra: width of each view as % of its height (56 = 9:16 phone shape). */
    val width: Int = 56,
    /** Extra: draw a thin frame around each view. */
    val border: Boolean = true,
)

/** True while the VR settings are open: the frame of each eye is outlined so it can be matched to the goggles. */
object VrGuide {
    val on = MutableStateFlow(false)
}

object Prefs {
    private lateinit var sp: SharedPreferences

    val vr = MutableStateFlow(VrCfg())

    fun setVr(c: VrCfg) {
        sp.edit()
            .putBoolean("vr_on", c.on).putInt("vr2_eye", c.eye).putInt("vr2_v", c.v).putInt("vr2_h", c.h)
            .putInt("vr2_ui", c.ui).putInt("vr2_sys", c.sys)
            .putInt("vr2_boxW", c.boxW).putInt("vr2_cutL", c.cutL).putInt("vr2_cutR", c.cutR)
            .putInt("vr2_boxH", c.boxH).putInt("vr2_cutT", c.cutT).putInt("vr2_cutB", c.cutB)
            .putInt("vr2_lx", c.lx).putInt("vr2_ly", c.ly).putInt("vr2_rx", c.rx).putInt("vr2_ry", c.ry)
            .putInt("vr_width", c.width).putBoolean("vr_border", c.border).apply()
        vr.value = c
    }

    private fun loadVr(density: Float): VrCfg {
        val d = VrCfg()
        if (!sp.contains("vr2_ui") && sp.contains("vr_size")) {
            // Older version: keep the user's calibration (it was in dp, now px).
            return d.copy(
                on = sp.getBoolean("vr_on", d.on),
                boxH = sp.getInt("vr_size", 100).coerceIn(30, 100),
                ui = sp.getInt("vr_zoom", d.ui).coerceIn(30, 150),
                eye = (sp.getInt("vr_eye", 0) * density).toInt().coerceIn(-300, 300),
                v = (sp.getInt("vr_y", 0) * density).toInt().coerceIn(-200, 200),
                h = (sp.getInt("vr_x", 0) * density).toInt().coerceIn(-300, 300),
                width = sp.getInt("vr_width", d.width),
                border = sp.getBoolean("vr_border", d.border),
            )
        }
        return VrCfg(
            sp.getBoolean("vr_on", d.on),
            sp.getInt("vr2_eye", d.eye), sp.getInt("vr2_v", d.v), sp.getInt("vr2_h", d.h),
            sp.getInt("vr2_ui", d.ui), sp.getInt("vr2_sys", d.sys),
            sp.getInt("vr2_boxW", d.boxW), sp.getInt("vr2_cutL", d.cutL), sp.getInt("vr2_cutR", d.cutR),
            sp.getInt("vr2_boxH", d.boxH), sp.getInt("vr2_cutT", d.cutT), sp.getInt("vr2_cutB", d.cutB),
            sp.getInt("vr2_lx", d.lx), sp.getInt("vr2_ly", d.ly), sp.getInt("vr2_rx", d.rx), sp.getInt("vr2_ry", d.ry),
            sp.getInt("vr_width", d.width), sp.getBoolean("vr_border", d.border),
        )
    }

    /** Whether the user wants this phone to be reachable by other phones. */
    val sharing = MutableStateFlow(true)
    val peers = MutableStateFlow<List<Peer>>(emptyList())

    fun init(c: Context) {
        sp = c.getSharedPreferences("elena_explorer", Context.MODE_PRIVATE)
        // No global switch any more: every start of the app makes this phone reachable, and the Share button
        // of each paired device decides who may use it.
        sharing.value = true
        sp.edit().putBoolean("sharing", true).apply()
        peers.value = loadPeers()
        vr.value = loadVr(c.resources.displayMetrics.density)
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

    /** Keep paired-phone downloads going: restart by itself after being killed or after a reboot. */
    var dlKeepAlive: Boolean
        get() = sp.getBoolean("dl_keepalive", true)
        set(v) {
            sp.edit().putBoolean("dl_keepalive", v).apply()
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

    /** Publish this device's internet address to the Supabase directory (off by default). */
    var wanPublish: Boolean
        get() = sp.getBoolean("wan_pub", false)
        set(v) {
            sp.edit().putBoolean("wan_pub", v).apply()
        }

    /** Port opened on the router; 0 = same as the server port. */
    var wanPort: Int
        get() = sp.getInt("wan_port", 0)
        set(v) {
            sp.edit().putInt("wan_port", v).apply()
        }

    val wanSecret: String
        get() = sp.getString("wan_secret", null) ?: (genToken() + genToken()).also {
            sp.edit().putString("wan_secret", it).apply()
        }

    /** Favourite folders (kept only on this phone). */
    var favsJson: String
        get() = sp.getString("favs", "[]") ?: "[]"
        set(v) {
            sp.edit().putString("favs", v).apply()
        }

    /** Folder sync / backup jobs (kept only on this phone). */
    var syncJson: String
        get() = sp.getString("sync_jobs", "[]") ?: "[]"
        set(v) {
            sp.edit().putString("sync_jobs", v).apply()
        }

    /** Folders chosen as gallery albums (kept only on this phone). */
    var albumsJson: String
        get() = sp.getString("albums", "[]") ?: "[]"
        set(v) {
            sp.edit().putString("albums", v).apply()
        }

    /**
     * Folders the owner of this phone hid. An entry is a full path, or a star, slash and name for every folder with that name.
     * Android's own ".thumbnails" folder is hidden from the start; it can be shown again in Settings.
     */
    fun hiddenFolders(): List<String> {
        if (!sp.getBoolean("hidden_init", false)) {
            sp.edit().putStringSet("hidden_folders", setOf("*/.thumbnails")).putBoolean("hidden_init", true).apply()
        }
        return (sp.getStringSet("hidden_folders", emptySet()) ?: emptySet()).sorted()
    }

    fun isHiddenFolder(path: String, name: String): Boolean {
        val l = hiddenFolders()
        return l.contains(path) || l.contains("*/$name")
    }

    fun setHiddenFolder(entry: String, on: Boolean) {
        val s = hiddenFolders().toMutableSet()
        if (on) s.add(entry) else s.remove(entry)
        sp.edit().putStringSet("hidden_folders", s).apply()
    }

    /** Storages and folders hidden only from paired devices (this phone still shows them). Entry = full path. */
    fun shareHidden(): List<String> = (sp.getStringSet("hidden_share", emptySet()) ?: emptySet()).sorted()

    fun isShareHidden(path: String) = shareHidden().contains(path)

    fun setShareHidden(path: String, on: Boolean) {
        val s = shareHidden().toMutableSet()
        if (on) s.add(path) else s.remove(path)
        sp.edit().putStringSet("hidden_share", s).apply()
    }

    /** Storages and folders hidden from this phone's own lists only. Entry = device id, bar, full path. */
    fun viewHidden(): List<String> = (sp.getStringSet("hidden_view", emptySet()) ?: emptySet()).sorted()

    fun isViewHidden(src: String, path: String) = viewHidden().contains("$src|$path")

    fun setViewHidden(src: String, path: String, on: Boolean) {
        val s = viewHidden().toMutableSet()
        if (on) s.add("$src|$path") else s.remove("$src|$path")
        sp.edit().putStringSet("hidden_view", s).apply()
    }

    /** Hide empty standard folders (Movies, Music, Pictures...) that Android keeps recreating. */
    var hideEmptyStd: Boolean
        get() = sp.getBoolean("hide_std", true)
        set(v) {
            sp.edit().putBoolean("hide_std", v).apply()
        }

    /** Paired devices may open remote control without the owner tapping Allow each time (needs one Allow after the app starts). */
    var rcAuto: Boolean
        get() = sp.getBoolean("rc_auto", false)
        set(v) {
            sp.edit().putBoolean("rc_auto", v).apply()
        }

    var updateVariant: String
        get() = sp.getString("update_variant", null) ?: if (BuildConfig.LEGACY) "tv" else if (BuildConfig.BOX) "box" else "phone"
        set(v) { sp.edit().putString("update_variant", v).apply() }

    /** Restart Shadow Explorer within 5 seconds if it stops (on by default for the TV / box build). */
    var keepAlive: Boolean
        get() = sp.getBoolean("keep_alive", BuildConfig.LEGACY || BuildConfig.BOX)
        set(v) {
            sp.edit().putBoolean("keep_alive", v).apply()
        }

    /** Battery saver: in the background Shadow Explorer only runs while a download or transfer is going (no sharing server, no watchdog). */
    var bgOnlyDl: Boolean
        get() = sp.getBoolean("bg_only_dl", false)
        set(v) {
            sp.edit().putBoolean("bg_only_dl", v).apply()
        }

    /** A paired device may tell this device about ANOTHER paired device (so both list each other). */
    var allowIntro: Boolean
        get() = sp.getBoolean("allow_intro", true)
        set(v) {
            sp.edit().putBoolean("allow_intro", v).apply()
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
