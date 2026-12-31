package com.elena.explorer

import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

object Net {
    /** Accepts exactly one certificate: the one whose SHA-256 matches the pairing code. */
    class PinTrust(private val fp: String) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
            throw CertificateException("client auth not supported")
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
            val c = chain?.firstOrNull() ?: throw CertificateException("empty certificate chain")
            if (!sha256Hex(c.encoded).equals(fp, ignoreCase = true)) {
                throw CertificateException("Certificate does not match the paired device")
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val clients = ConcurrentHashMap<String, OkHttpClient>()
    private val lastGood = ConcurrentHashMap<String, String>()

    /** Battery of each paired device that has one: percent and whether it is charging (from its last answer). */
    val battery = ConcurrentHashMap<String, Pair<Int, Boolean>>()
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "elx-net").apply { isDaemon = true }
    }

    fun clientFor(p: Peer): OkHttpClient = clients.getOrPut(p.id + ":" + p.fp) {
        val tm = PinTrust(p.fp)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(tm), SecureRandom())
        OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .addInterceptor { c -> c.proceed(c.request().newBuilder().header("X-Peer", Prefs.deviceId).build()) }
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .build()
    }

    /**
     * Tells [p] about this phone so it lists this phone as a paired device too (no need to scan or type a
     * code there - handy for a TV without a camera). Returns true when the other device accepted.
     * An older version of the app answers 404, which is fine: nothing happens.
     */
    fun introduce(p: Peer): Boolean {
        return try {
            Tls.init(App.instance)
            val body = org.json.JSONObject()
                .put("id", Prefs.deviceId)
                .put("n", Prefs.deviceName)
                .put("t", Prefs.token)
                .put("f", Tls.fingerprint)
                .put("a", org.json.JSONArray(ServerState.addresses()))
                .toString()
            val tries = (listOfNotNull(lastGood[p.id]) + p.addrs).distinct()
            for (hp in tries) {
                try {
                    val (h, port) = splitHostPort(hp)
                    val url = HttpUrl.Builder().scheme("https").host(h).port(port).addPathSegments("api/pair").build()
                    val client = clientFor(p).newBuilder()
                        .connectTimeout(4, TimeUnit.SECONDS)
                        .readTimeout(8, TimeUnit.SECONDS)
                        .callTimeout(12, TimeUnit.SECONDS)
                        .build()
                    val req = Request.Builder().url(url).header("X-Token", p.token)
                        .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), body)).build()
                    client.newCall(req).execute().use { r ->
                        if (r.isSuccessful) return true
                        if (r.code == 404) return false
                    }
                } catch (e: Exception) {
                }
            }
            false
        } catch (e: Exception) {
            false
        }
    }

    /** Tells [to] about [who] (their id, name, token, certificate and addresses). Returns null when accepted, else why not. */
    private fun postPair(to: Peer, who: Peer): String? {
        val body = org.json.JSONObject()
            .put("id", who.id).put("n", who.name).put("t", who.token).put("f", who.fp)
            .put("a", org.json.JSONArray(who.addrs)).toString()
        var why = "${to.name} cannot be reached"
        val tries = (listOfNotNull(lastGood[to.id]) + to.addrs).distinct()
        for (hp in tries) {
            try {
                val (h, port) = splitHostPort(hp)
                val url = HttpUrl.Builder().scheme("https").host(h).port(port).addPathSegments("api/pair").build()
                val client = clientFor(to).newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()
                val req = Request.Builder().url(url).header("X-Token", to.token)
                    .post(okhttp3.RequestBody.create("application/json".toMediaTypeOrNull(), body)).build()
                client.newCall(req).execute().use { r ->
                    if (r.isSuccessful) return null
                    why = when (r.code) {
                        403 -> "${to.name} does not allow other devices to add devices (turn it on there)"
                        404 -> "${to.name} runs an older version that cannot do this"
                        else -> "${to.name} said no (${r.code})"
                    }
                    return why
                }
            } catch (e: Exception) {
            }
        }
        return why
    }

    /** Makes [a] and [b] list each other as paired devices. Returns null on success, else a message. */
    fun pairBetween(a: Peer, b: Peer): String? {
        val e1 = postPair(a, b)
        val e2 = postPair(b, a)
        return when {
            e1 == null && e2 == null -> null
            e1 != null && e2 != null -> "$e1. $e2"
            else -> e1 ?: e2
        }
    }

    fun splitHostPort(hp: String): Pair<String, Int> {
        val i = hp.lastIndexOf(':')
        if (i < 0) return Pair(hp, Prefs.port)
        return Pair(hp.substring(0, i), hp.substring(i + 1).toIntOrNull() ?: Prefs.port)
    }

    fun forget(peerId: String) {
        lastGood.remove(peerId)
    }

    fun candidates(p: Peer): List<String> {
        val out = LinkedHashSet<String>()
        Nsd.found.value.entries.firstOrNull { p.id.startsWith(it.key) }?.let { out += it.value }
        lastGood[p.id]?.let { out += it }
        out += p.addrs
        return out.toList()
    }

    /** Quick GET /api/info against one address. Throws if it cannot be reached or refuses us. */
    fun pingAt(p: Peer, hostPort: String): JSONObject {
        val (h, port) = splitHostPort(hostPort)
        val url = HttpUrl.Builder().scheme("https").host(h).port(port).addPathSegments("api/info").build()
        val client = clientFor(p).newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder().url(url).header("X-Token", p.token).build()
        client.newCall(req).execute().use { r ->
            if (r.code == 401) throw SourceException("Access denied - pair this device again", 401)
            if (!r.isSuccessful) throw SourceException("HTTP ${r.code}", r.code)
            return JSONObject(r.body?.string() ?: "{}")
        }
    }

    /** Finds a working address (all tried in parallel) and remembers it. */
    fun resolveBase(p: Peer, force: Boolean = false): String {
        if (!force) lastGood[p.id]?.let { return it }
        val cands = candidates(p)
        val tasks = ArrayList<Callable<Pair<String, JSONObject>>>()
        cands.forEach { c -> tasks += Callable { Pair(c, pingAt(p, c)) } }
        // Last resort: the internet address the device published in the Supabase directory.
        tasks += Callable {
            val hp = Wan.lookup(p.id) ?: throw SourceException("no internet address", 0)
            if (hp in cands) throw SourceException("already tried", 0)
            Pair(hp, pingAt(p, hp))
        }
        val res = try {
            pool.invokeAny(tasks)
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is SourceException && cause.status == 401) throw cause
            throw SourceException("Cannot reach ${p.name} (${cause?.message ?: "no answer"})", 0)
        }
        lastGood[p.id] = res.first
        if (res.second.has("bat")) battery[p.id] = Pair(res.second.optInt("bat"), res.second.optBoolean("chg")) else battery.remove(p.id)
        mergeAddrs(p, res.first, res.second)
        return res.first
    }

    private fun mergeAddrs(p: Peer, used: String, info: JSONObject) {
        val ret = info.optJSONArray("addrs")
        val fresh = ArrayList<String>()
        fresh += used
        if (ret != null) for (i in 0 until ret.length()) fresh += ret.getString(i)
        fresh += p.addrs
        val merged = fresh.distinct().take(8)
        Prefs.updatePeerAddrs(p.id, merged)
    }

    // ---- addresses ----

    fun lanIps(): List<String> {
        val out = ArrayList<String>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces().toList()) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                val ok = n.startsWith("wlan") || n.startsWith("eth") || n.startsWith("ap") ||
                    n.startsWith("swlan") || n.startsWith("rndis") || n.startsWith("usb") ||
                    n.startsWith("br") || n.startsWith("softap") || n.startsWith("p2p")
                if (!ok) continue
                for (a in ni.inetAddresses.toList()) {
                    if (a is Inet4Address && !a.isLoopbackAddress) a.hostAddress?.let { out += it }
                }
            }
        } catch (e: Exception) {
        }
        return out.distinct()
    }

    fun isPrivateIp(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168) ||
            (p[0] == 169 && p[1] == 254)
    }

    fun isCgnatIp(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        return p.size == 4 && p[0] == 100 && p[1] in 64..127
    }

    /** The address the wider internet sees us as (may differ from the router's WAN IP behind CGNAT). */
    fun fetchWebIp(): String? {
        return try {
            val c = URL("https://api.ipify.org").openConnection() as HttpURLConnection
            c.connectTimeout = 5000
            c.readTimeout = 5000
            val s = c.inputStream.bufferedReader().readText().trim()
            c.disconnect()
            if (Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(s)) s else null
        } catch (e: Exception) {
            null
        }
    }
}
