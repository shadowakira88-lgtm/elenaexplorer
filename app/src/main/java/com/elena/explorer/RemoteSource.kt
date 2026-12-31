package com.elena.explorer

import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Files on another phone, reached through its Shadow Explorer server. */
class RemoteSource(private val peerId: String) : FileSource {
    override val id get() = peerId
    override val label get() = Prefs.peers.value.firstOrNull { it.id == peerId }?.name ?: "Device"

    private fun peer(): Peer =
        Prefs.peers.value.firstOrNull { it.id == peerId } ?: throw SourceException("Device was removed", 404)

    private fun url(p: Peer, ep: String, params: List<Pair<String, String>>): HttpUrl {
        val (h, port) = Net.splitHostPort(Net.resolveBase(p))
        val b = HttpUrl.Builder().scheme("https").host(h).port(port).addPathSegments("api/$ep")
        for ((k, v) in params) b.addQueryParameter(k, v)
        return b.build()
    }

    private fun errMsg(r: Response): String {
        val txt = try {
            r.body?.string() ?: ""
        } catch (e: Exception) {
            ""
        }
        return try {
            JSONObject(txt).optString("error", "HTTP ${r.code}")
        } catch (e: Exception) {
            "HTTP ${r.code}"
        }
    }

    private fun exec(
        method: String,
        ep: String,
        params: List<Pair<String, String>> = emptyList(),
        body: RequestBody? = null,
        retry: Boolean = true,
    ): Response {
        val p = peer()
        try {
            val rb = body ?: if (method == "GET") null else ByteArray(0).toRequestBody()
            val req = Request.Builder().url(url(p, ep, params)).header("X-Token", p.token)
                .method(method, rb).build()
            val r = Net.clientFor(p).newCall(req).execute()
            if (!r.isSuccessful) {
                val code = r.code
                val m = errMsg(r)
                r.close()
                if (code == 401) throw SourceException("Access denied - pair this device again", 401)
                throw SourceException(m, code)
            }
            return r
        } catch (e: SourceException) {
            throw e
        } catch (e: IOException) {
            Net.forget(peerId)
            if (retry && body == null) return exec(method, ep, params, body, false)
            throw SourceException("Connection failed: ${e.message}", 0)
        }
    }

    private fun json(r: Response): JSONObject = r.use { JSONObject(it.body?.string() ?: "{}") }

    override fun roots(): List<RootInfo> {
        val j = json(exec("GET", "info"))
        val a = j.optJSONArray("roots") ?: return emptyList()
        return (0 until a.length()).map {
            val o = a.getJSONObject(it)
            RootInfo(o.getString("p"), o.getString("l"), o.optLong("t"), o.optLong("f"))
        }
    }

    override fun list(path: String): List<FEntry> {
        val j = json(exec("GET", "list", listOf("path" to path)))
        val a = j.getJSONArray("entries")
        return (0 until a.length()).map {
            val o = a.getJSONObject(it)
            FEntry(o.getString("n"), joinPath(path, o.getString("n")), o.getBoolean("d"), o.optLong("s"), o.optLong("m"))
        }
    }

    override fun stat(path: String): FEntry? {
        return try {
            val o = json(exec("GET", "stat", listOf("path" to path)))
            FEntry(o.getString("n"), path, o.getBoolean("d"), o.optLong("s"), o.optLong("m"))
        } catch (e: SourceException) {
            if (e.status == 404) null else throw e
        }
    }

    override fun mkdir(path: String) {
        exec("POST", "mkdir", listOf("path" to path)).close()
    }

    override fun delete(path: String, recursive: Boolean) {
        exec("POST", "delete", listOf("path" to path, "recursive" to if (recursive) "1" else "0")).close()
    }

    override fun setShareHidden(path: String, hidden: Boolean) {
        exec("POST", "hide", listOf("path" to path, "on" to if (hidden) "1" else "0", "mode" to "share")).close()
    }

    override fun setHidden(path: String, hidden: Boolean) {
        exec("POST", "hide", listOf("path" to path, "on" to if (hidden) "1" else "0")).close()
    }

    override fun rename(from: String, to: String) {
        exec("POST", "rename", listOf("path" to from, "to" to to)).close()
    }

    override fun copyWithin(from: String, to: String) {
        exec("POST", "copy", listOf("path" to from, "to" to to)).close()
    }

    // ---- apps on the other device ----

    fun infoJson(): JSONObject = json(exec("GET", "info"))

    /** Installed apps: {platform, apps:[{n,p,v,c,s}], canInstall}. */
    fun apps(): JSONObject = json(exec("GET", "apps"))

    // ---- downloads running on the other device (torrents, links, videos it was asked to fetch) ----

    fun dlList(): List<DlJob> {
        val a = json(exec("GET", "dl-list")).optJSONArray("jobs") ?: return emptyList()
        val out = ArrayList<DlJob>()
        for (i in 0 until a.length()) {
            try {
                out += DlJob.fromJson(a.getJSONObject(i))
            } catch (e: Exception) {
            }
        }
        return out
    }

    fun dlPause(id: String) {
        exec("POST", "dl-pause", listOf("id" to id)).close()
    }

    fun dlResume(id: String) {
        exec("POST", "dl-resume", listOf("id" to id)).close()
    }

    fun dlCancel(id: String) {
        exec("POST", "dl-cancel", listOf("id" to id)).close()
    }

    fun dlClear() {
        exec("POST", "dl-clear").close()
    }

    // ---- remote control of the other device ----

    class RcFrame(val seq: Long, val jpeg: ByteArray?)

    fun rcInfo(): JSONObject = json(exec("GET", "rc-info"))
    fun rcRequest() {
        exec("POST", "rc-request").close()
    }

    /** The newest picture of the other screen; [RcFrame.jpeg] is null when nothing changed since [since]. */
    fun rcFrame(w: Int, q: Int, since: Long): RcFrame {
        val r = exec("GET", "rc-frame", listOf("w" to "$w", "q" to "$q", "since" to "$since"))
        r.use {
            val sq = it.header("X-Seq")?.toLongOrNull() ?: 0L
            return if (it.code == 204) RcFrame(sq, null) else RcFrame(sq, it.body?.bytes())
        }
    }

    fun rcTap(x: Float, y: Float, ms: Long) {
        exec("POST", "rc-tap", listOf("x" to "$x", "y" to "$y", "ms" to "$ms")).close()
    }

    fun rcSwipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) {
        exec("POST", "rc-swipe", listOf("x1" to "$x1", "y1" to "$y1", "x2" to "$x2", "y2" to "$y2", "ms" to "$ms")).close()
    }

    fun rcKey(k: String) {
        exec("POST", "rc-key", listOf("k" to k)).close()
    }

    fun rcText(t: String) {
        exec("POST", "rc-text", listOf("t" to t)).close()
    }

    fun rcMove(dx: Float, dy: Float) {
        exec("POST", "rc-move", listOf("dx" to "$dx", "dy" to "$dy")).close()
    }

    fun rcScroll(dx: Int, dy: Int) {
        exec("POST", "rc-scroll", listOf("dx" to "$dx", "dy" to "$dy")).close()
    }

    fun rcClick(b: String) {
        exec("POST", "rc-click", listOf("b" to b)).close()
    }

    /** A pointer at a spot (0..1 of the other screen) with a button pressed or released: a = move, down, up; b = l, r, m. */
    fun rcMouse(x: Float, y: Float, a: String, b: String) {
        exec("POST", "rc-mouse", listOf("x" to "$x", "y" to "$y", "a" to a, "b" to b)).close()
    }

    /** Smooth scrolling in wheel units (120 = one notch): v > 0 = up, h > 0 = right. */
    fun rcWheel(v: Int, h: Int) {
        exec("POST", "rc-wheel", listOf("v" to "$v", "h" to "$h")).close()
    }

    /** Whether the other screen draws its mouse pointer (touch mode hides it). */
    fun rcCursor(on: Boolean) {
        exec("POST", "rc-cursor", listOf("on" to if (on) "1" else "0")).close()
    }

    fun rcDisplay(i: Int) {
        exec("POST", "rc-display", listOf("i" to "$i")).close()
    }

    fun rcDpad(k: String) {
        exec("POST", "rc-dpad", listOf("k" to k)).close()
    }

    fun rcStop() {
        exec("POST", "rc-stop").close()
    }

    fun installStatus(pkg: String): JSONObject = json(exec("GET", "install-status", listOf("pkg" to pkg)))

    fun launch(pkg: String) {
        exec("POST", "launch", listOf("pkg" to pkg)).close()
    }

    /** Sends an installer file to the other device (the device decides what to do with it). */
    fun pushInstall(file: File, params: List<Pair<String, String>>, onProgress: (Float) -> Unit) {
        val total = file.length()
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = total
            override fun writeTo(sink: BufferedSink) {
                file.inputStream().use { ins ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (total > 0 && now - last > 150) {
                            last = now
                            onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }
        exec("PUT", "install", params, body, retry = false).close()
    }

    /** Direct address of a file on the other phone (for streaming video). */
    fun mediaUrl(path: String): String = url(peer(), "get", listOf("path" to path)).toString()

    fun httpClient() = Net.clientFor(peer())

    fun tokenValue(): String = peer().token

    override fun thumb(path: String): ByteArray? {
        return try {
            exec("GET", "thumb", listOf("path" to path)).use { it.body?.bytes() }
        } catch (e: SourceException) {
            null
        }
    }

    override fun openRead(path: String): InputStream {
        val r = exec("GET", "get", listOf("path" to path))
        val b = r.body ?: run {
            r.close()
            throw SourceException("Empty response", 500)
        }
        return b.byteStream()
    }

    override fun write(path: String, size: Long, mtime: Long, input: InputStream) {
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = size
            override fun writeTo(sink: BufferedSink) {
                sink.writeAll(input.source())
            }
        }
        exec("PUT", "put", listOf("path" to path, "mtime" to "$mtime"), body, retry = false).close()
    }
}
