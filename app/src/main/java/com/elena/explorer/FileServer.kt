package com.elena.explorer

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Tiny HTTPS file server. Every request needs the secret token from the pairing code.
 * Endpoints: info list stat get put mkdir rename delete copy apps install install-status launch (all under /api/),
 * and the remote downloader: dl-add (PUT, JSON body) dl-list dl-pause dl-resume dl-cancel dl-clear.
 */
class FileServer(private val port: Int) {
    private class Req(
        val method: String,
        val path: String,
        val q: Map<String, String>,
        val h: Map<String, String>,
    )

    private class Fail(var count: Int, var until: Long)

    @Volatile
    private var running = false
    private var ss: SSLServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "elx-conn").apply { isDaemon = true }
    }
    private val fails = ConcurrentHashMap<String, Fail>()
    private val active = AtomicInteger(0)

    fun start() {
        val s = Tls.serverContext().serverSocketFactory.createServerSocket() as SSLServerSocket
        s.reuseAddress = true
        s.bind(InetSocketAddress(port), 64)
        ss = s
        running = true
        Thread({ acceptLoop(s) }, "elx-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        running = false
        try {
            ss?.close()
        } catch (e: Exception) {
        }
        pool.shutdownNow()
        ServerState.clients.value = 0
    }

    private fun acceptLoop(s: SSLServerSocket) {
        while (running) {
            val c = try {
                s.accept()
            } catch (e: IOException) {
                if (!running) break
                Thread.sleep(50)
                continue
            }
            try {
                pool.execute { serve(c as SSLSocket) }
            } catch (e: Exception) {
                try {
                    c.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun serve(sock: SSLSocket) {
        ServerState.clients.value = active.incrementAndGet()
        try {
            sock.soTimeout = 180_000
            sock.keepAlive = true
            sock.tcpNoDelay = true
            val ip = sock.inetAddress?.hostAddress ?: "?"
            val inp = BufferedInputStream(sock.inputStream, 65536)
            val out = BufferedOutputStream(sock.outputStream, 65536)
            while (running) {
                val req = readRequest(inp) ?: break
                val keep = try {
                    handle(req, inp, out, ip)
                } catch (e: Exception) {
                    false
                }
                out.flush()
                if (!keep) break
            }
        } catch (e: Exception) {
            // connection dropped, handshake failed (wrong cert pinned), timeout...
            AppLog.add("server", "connection ended: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
            ServerState.clients.value = active.decrementAndGet()
        }
    }

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = i.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 16384) throw IOException("line too long")
        }
        return sb.toString()
    }

    private fun readRequest(i: InputStream): Req? {
        val line = readLine(i) ?: return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        val target = parts[1]
        val qi = target.indexOf('?')
        val path = if (qi < 0) target else target.substring(0, qi)
        val q = HashMap<String, String>()
        if (qi >= 0) {
            for (kv in target.substring(qi + 1).split('&')) {
                if (kv.isEmpty()) continue
                val e = kv.indexOf('=')
                val k = if (e < 0) kv else kv.substring(0, e)
                val v = if (e < 0) "" else kv.substring(e + 1)
                q[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            }
        }
        val h = HashMap<String, String>()
        while (true) {
            val l = readLine(i) ?: return null
            if (l.isEmpty()) break
            val c = l.indexOf(':')
            if (c > 0) h[l.substring(0, c).trim().lowercase()] = l.substring(c + 1).trim()
        }
        return Req(parts[0].uppercase(), path, q, h)
    }

    private fun status(code: Int) = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        411 -> "Length Required"
        416 -> "Range Not Satisfiable"
        429 -> "Too Many Requests"
        else -> "Error"
    }

    private fun send(out: OutputStream, code: Int, ctype: String, body: ByteArray) {
        val head = "HTTP/1.1 $code ${status(code)}\r\nContent-Type: $ctype\r\n" +
            "Content-Length: ${body.size}\r\nConnection: keep-alive\r\n\r\n"
        out.write(head.toByteArray())
        out.write(body)
    }

    private fun sendJson(out: OutputStream, code: Int, j: JSONObject) =
        send(out, code, "application/json; charset=utf-8", j.toString().toByteArray())

    private fun err(msg: String) = JSONObject().put("error", msg)

    private fun need(req: Req, key: String): String =
        req.q[key] ?: throw SourceException("Missing parameter: $key", 400)

    private fun writable() {
        if (Prefs.readOnly) throw SourceException("This phone is in read-only mode", 403)
    }

    /** @return true to keep the connection open */
    private fun handle(req: Req, inp: InputStream, out: OutputStream, ip: String): Boolean {
        val now = System.currentTimeMillis()
        val f = fails[ip]
        if (f != null && f.until > now) {
            sendJson(out, 429, err("Too many wrong attempts, try later"))
            return false
        }
        val tok = req.h["x-token"] ?: ""
        if (!MessageDigest.isEqual(tok.toByteArray(), Prefs.token.toByteArray())) {
            val fi = fails.getOrPut(ip) { Fail(0, 0) }
            fi.count++
            if (fi.count >= 8) {
                fi.until = now + 5 * 60_000
                fi.count = 0
            }
            Thread.sleep(400)
            sendJson(out, 401, err("Bad token"))
            return false
        }
        fails.remove(ip)

        var putBody: BoundedInput? = null
        try {
            // Per-device switch: a paired device whose Share button is OFF on this phone is turned away
            // (it still sees this phone as online, so it can show a clear message).
            val caller = req.h["x-peer"]
            if (!caller.isNullOrEmpty() && req.path != "/api/info" && req.path != "/api/pair") {
                val cp = Prefs.peers.value.firstOrNull { it.id == caller }
                if (cp != null && !cp.share) throw SourceException("Sharing is off for this device on the other phone", 403)
            }
            when (req.path) {
                "/api/pair" -> {
                    if (req.method != "POST") throw SourceException("Use POST", 405)
                    val len = req.h["content-length"]?.toLongOrNull() ?: throw SourceException("Length required", 411)
                    if (len < 0 || len > 65536) throw SourceException("Request too big", 400)
                    val j = org.json.JSONObject(String(BoundedInput(inp, len).readBytes()))
                    val a = j.optJSONArray("a")
                    val list = if (a == null) emptyList() else (0 until a.length()).map { a.getString(it) }
                    val id = j.getString("id")
                    if (id == Prefs.deviceId) throw SourceException("That is this phone", 400)
                    // a paired device telling us about ANOTHER device needs the owner's permission (Settings on this phone)
                    if (!caller.isNullOrEmpty() && caller != id && !Prefs.allowIntro) throw SourceException("This device does not accept devices added by others", 403)
                    val old = Prefs.peers.value.firstOrNull { it.id == id }
                    if (old == null) {
                        val np = Peer(id, j.optString("n", "Device"), j.getString("t"), j.getString("f"), list.take(8))
                        Prefs.savePeer(np)
                        toast("${np.name} was added to your paired devices")
                    } else if (old.fp == j.getString("f")) {
                        // already known: only refresh where to find it
                        Prefs.updatePeerAddrs(id, (list + old.addrs).distinct().take(8))
                    }
                    Prefs.markIntroduced(id)
                    sendJson(out, 200, JSONObject().put("ok", true).put("name", Prefs.deviceName))
                }
                "/api/info" -> sendJson(out, 200, info())
                "/api/list" -> {
                    val items = LocalSource.list(need(req, "path"))
                    val arr = JSONArray()
                    for (e in items) if (!(e.dir && Prefs.isShareHidden(e.path))) arr.put(entryJson(e))
                    sendJson(out, 200, JSONObject().put("entries", arr))
                }
                "/api/stat" -> {
                    val e = LocalSource.stat(need(req, "path")) ?: throw SourceException("Not found", 404)
                    sendJson(out, 200, entryJson(e))
                }
                "/api/apps" -> {
                    val pm = App.instance.packageManager
                    sendJson(
                        out, 200,
                        JSONObject().put("platform", "android").put("apps", RemoteApps.list(App.instance))
                            .put("canInstall", pm.canRequestPackageInstalls()),
                    )
                }
                "/api/install" -> {
                    if (req.method != "PUT") throw SourceException("Use PUT", 405)
                    val len = req.h["content-length"]?.toLongOrNull() ?: throw SourceException("Length required", 411)
                    val body = BoundedInput(inp, len)
                    putBody = body
                    RemoteApps.receive(App.instance, need(req, "pkg"), len, body)
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/install-status" -> sendJson(out, 200, RemoteApps.statusOf(need(req, "pkg")))
                "/api/launch" -> {
                    RemoteApps.launch(App.instance, need(req, "pkg"))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/dl-add" -> {
                    if (req.method != "PUT") throw SourceException("Use PUT", 405)
                    val len = req.h["content-length"]?.toLongOrNull() ?: throw SourceException("Length required", 411)
                    if (len > 256 * 1024) throw SourceException("Request too large", 400)
                    val body = BoundedInput(inp, len)
                    putBody = body
                    val text = String(body.readBytes(), Charsets.UTF_8)
                    writable()
                    val job = try {
                        RemoteDl.add(JSONObject(text), req.q["from"] ?: "")
                    } catch (e: org.json.JSONException) {
                        throw SourceException("Bad request", 400)
                    }
                    sendJson(out, 200, JSONObject().put("ok", true).put("id", job.id))
                }
                "/api/dl-list" -> sendJson(out, 200, JSONObject().put("jobs", RemoteDl.toJsonList()))
                "/api/dl-pause" -> {
                    RemoteDl.pause(need(req, "id"))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/dl-resume" -> {
                    writable()
                    RemoteDl.resume(need(req, "id"))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/dl-cancel" -> {
                    RemoteDl.cancel(need(req, "id"))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/dl-clear" -> {
                    RemoteDl.clearFinished()
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-info" -> sendJson(out, 200, Rc.infoJson())
                "/api/rc-request" -> {
                    Rc.request(Prefs.peers.value.firstOrNull { it.id == caller }?.name ?: "A paired device")
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-frame" -> {
                    if (!Rc.active.value) throw SourceException("The owner has not allowed remote control yet. Tap Allow on that device.", 409)
                    val since = req.q["since"]?.toLongOrNull() ?: -1L
                    val sq = Rc.seq
                    if (since == sq) {
                        out.write("HTTP/1.1 204 No Content\r\nX-Seq: $sq\r\nContent-Length: 0\r\nConnection: keep-alive\r\n\r\n".toByteArray())
                    } else {
                        val jp = Rc.jpeg((req.q["w"]?.toIntOrNull() ?: 720).coerceIn(160, 1920), (req.q["q"]?.toIntOrNull() ?: 55).coerceIn(20, 90))
                            ?: throw SourceException("No picture yet", 409)
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nX-Seq: $sq\r\nContent-Length: ${jp.size}\r\nConnection: keep-alive\r\n\r\n").toByteArray())
                        out.write(jp)
                    }
                }
                "/api/rc-tap" -> {
                    writable()
                    Rc.requireInput().tap(need(req, "x").toFloat(), need(req, "y").toFloat(), req.q["ms"]?.toLongOrNull() ?: 50L)
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-swipe" -> {
                    writable()
                    Rc.requireInput().swipe(need(req, "x1").toFloat(), need(req, "y1").toFloat(), need(req, "x2").toFloat(), need(req, "y2").toFloat(), req.q["ms"]?.toLongOrNull() ?: 300L)
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-key" -> {
                    writable()
                    Rc.requireInput().key(need(req, "k"))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-text" -> {
                    writable()
                    Rc.requireInput().text(need(req, "t"))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-mouse" -> {
                    writable()
                    Rc.requireInput().mouse(need(req, "x").toFloat(), need(req, "y").toFloat(), req.q["a"] ?: "move", req.q["b"] ?: "l")
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-wheel" -> {
                    writable()
                    Rc.requireInput().wheel((req.q["v"]?.toDoubleOrNull() ?: 0.0).toInt(), (req.q["h"]?.toDoubleOrNull() ?: 0.0).toInt())
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-cursor" -> {
                    Rc.cursorOn = req.q["on"] != "0"
                    if (!Rc.cursorOn) RcAccessibility.inst?.hideCursor()
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-move" -> {
                    writable()
                    Rc.requireInput().move(need(req, "dx").toFloat(), need(req, "dy").toFloat())
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-scroll" -> {
                    writable()
                    Rc.requireInput().scroll(need(req, "dx").toFloat().toInt(), need(req, "dy").toFloat().toInt())
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-click" -> {
                    writable()
                    Rc.requireInput().click(need(req, "b"))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-dpad" -> {
                    writable()
                    Rc.requireInput().dpad(need(req, "k"))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rc-stop" -> {
                    Rc.viewerStop()
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/get" -> sendFile(req, out)
                "/api/thumb" -> {
                    val t = LocalSource.thumb(need(req, "path")) ?: throw SourceException("No preview", 404)
                    send(out, 200, "image/jpeg", t)
                }
                "/api/put" -> {
                    if (req.method != "PUT") throw SourceException("Use PUT", 405)
                    val len = req.h["content-length"]?.toLongOrNull() ?: throw SourceException("Length required", 411)
                    val body = BoundedInput(inp, len)
                    putBody = body
                    writable()
                    val mtime = req.q["mtime"]?.toLongOrNull() ?: 0L
                    LocalSource.write(need(req, "path"), len, mtime, body)
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/mkdir" -> {
                    writable()
                    LocalSource.mkdir(need(req, "path"))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/rename" -> {
                    writable()
                    LocalSource.rename(need(req, "path"), need(req, "to"))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/delete" -> {
                    writable()
                    LocalSource.delete(need(req, "path"), req.q["recursive"] == "1")
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/cast" -> {
                    if (req.method != "PUT") throw SourceException("Use PUT", 405)
                    val len = req.h["content-length"]?.toLongOrNull() ?: throw SourceException("Length required", 411)
                    if (len < 0 || len > 65536) throw SourceException("Request too big", 400)
                    val j = try { JSONObject(String(BoundedInput(inp, len).readBytes(), Charsets.UTF_8)) } catch (e: org.json.JSONException) { throw SourceException("Bad request", 400) }
                    val from = j.optString("from")
                    val path = j.optString("path")
                    if (path.isBlank()) throw SourceException("Nothing to play", 400)
                    val isUrl = path.startsWith("http://") || path.startsWith("https://")
                    if (!isUrl && from.isEmpty() && !java.io.File(path).isFile) throw SourceException("The file is not on this device", 404)
                    if (!isUrl && from.isNotEmpty() && Prefs.peers.value.none { it.id == from }) throw SourceException("This device is not paired with the sender's device", 404)
                    Cast.play(App.instance, Cast.Req(if (isUrl) "" else from, path, j.optString("name"), j.optLong("pos", 0L).coerceAtLeast(0L)))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/subs" -> {
                    // text subtitles built into a video of this device (mp4 / mkv), as .srt text, for a paired device that plays it
                    val f = LocalSource.jail(need(req, "path"))
                    if (!f.isFile) throw SourceException("Not a file", 404)
                    val arr = org.json.JSONArray()
                    val ext = f.extension.lowercase()
                    if (ext == "mp4" || ext == "m4v" || ext == "mov") {
                        for (t in Mp4Subs.extract(f)) arr.put(JSONObject().put("lang", t.lang).put("name", t.name).put("def", false).put("srt", Mp4Subs.toSrt(t.cues)))
                    } else if (ext == "mkv") {
                        for (t in MkvSubs.extract(f)) arr.put(JSONObject().put("lang", t.lang).put("name", t.name).put("def", t.isDefault).put("srt", MkvSubs.toSrt(t)))
                    }
                    sendJson(out, 200, JSONObject().put("tracks", arr))
                }
                "/api/hide" -> {
                    if (req.q["mode"] == "share") LocalSource.setShareHidden(need(req, "path"), req.q["on"] != "0")
                    else LocalSource.setHidden(need(req, "path"), req.q["on"] != "0")
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                "/api/copy" -> {
                    writable()
                    LocalSource.copyWithin(need(req, "path"), need(req, "to"))
                    sendJson(out, 200, JSONObject().put("ok", true))
                }
                else -> throw SourceException("Unknown endpoint", 404)
            }
            return true
        } catch (e: SourceException) {
            AppLog.add("server", "${req.method} ${req.path} refused: ${e.status} ${e.message}" + putInfo(putBody))
            drain(putBody, req, inp)
            sendJson(out, if (e.status in 400..499) e.status else 500, err(e.message ?: "Error"))
            return false
        } catch (e: Exception) {
            AppLog.add("server", "${req.method} ${req.path} failed" + putInfo(putBody), e)
            drain(putBody, req)
            sendJson(out, 500, err(e.message ?: e.toString()))
            return false
        }
    }

    /**
     * An upload failed half way (or was refused before reading it). Swallow what the sender is still
     * sending so it receives our real error message instead of just "Broken pipe".
     */
    private fun putInfo(b: BoundedInput?): String =
        if (b == null) "" else " (upload: got ${b.received} of ${b.total} bytes)"

    private fun drain(b0: BoundedInput?, req: Req, inp: InputStream? = null) {
        // an upload refused before its body was touched: skip the body so the sender gets our reason
        val b = b0 ?: run {
            val n = req.h["content-length"]?.toLongOrNull()
            if (inp == null || n == null || n <= 0 || (req.method != "PUT" && req.method != "POST")) return
            BoundedInput(inp, n)
        }
        try {
            val buf = ByteArray(64 * 1024)
            while (b.read(buf, 0, buf.size) >= 0) {
            }
        } catch (_: Exception) {
        }
    }

    private fun entryJson(e: FEntry) =
        JSONObject().put("n", e.name).put("d", e.dir).put("s", e.size).put("m", e.mtime)

    private fun info(): JSONObject {
        val roots = JSONArray()
        for (r in LocalSource.roots()) {
            if (Prefs.isShareHidden(r.path)) continue
            roots.put(JSONObject().put("p", r.path).put("l", r.label).put("t", r.total).put("f", r.free))
        }
        val o = JSONObject()
        try {
            // a phone or tablet tells its battery (a TV box has none)
            val b = App.instance.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            if (b != null && b.getBooleanExtra(android.os.BatteryManager.EXTRA_PRESENT, true)) {
                val lv = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
                val sc = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
                if (lv >= 0 && sc > 0) o.put("bat", lv * 100 / sc).put("chg", b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0)
            }
        } catch (_: Exception) {
        }
        return o
            .put("id", Prefs.deviceId)
            .put("name", Prefs.deviceName)
            .put("ver", 4)
            .put("dl", 1)
            .put("yt", 1)
            .put("torrent", 1)
            .put("platform", "android")
            .put("ro", Prefs.readOnly)
            .put("roots", roots)
            .put("addrs", JSONArray(ServerState.addresses()))
    }

    private fun sendFile(req: Req, out: OutputStream) {
        val file = LocalSource.jail(need(req, "path"))
        if (!file.isFile) throw SourceException("Not a file", 404)
        val total = file.length()
        var start = 0L
        var end = total - 1
        var partial = false
        val range = req.h["range"]
        if (range != null && total > 0) {
            val m = Regex("bytes=(\\d*)-(\\d*)").matchEntire(range.trim())
            if (m != null) {
                val a = m.groupValues[1]
                val b = m.groupValues[2]
                if (a.isNotEmpty()) {
                    start = a.toLong()
                    if (b.isNotEmpty()) end = minOf(b.toLong(), total - 1)
                } else if (b.isNotEmpty()) {
                    start = maxOf(0L, total - b.toLong())
                }
                partial = true
                if (start > end || start >= total) throw SourceException("Range not satisfiable", 416)
            }
        }
        val len = if (total == 0L) 0L else end - start + 1
        val head = StringBuilder()
        head.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        head.append("Content-Type: application/octet-stream\r\nAccept-Ranges: bytes\r\n")
        if (partial) head.append("Content-Range: bytes $start-$end/$total\r\n")
        head.append("Content-Length: $len\r\nConnection: keep-alive\r\n\r\n")
        out.write(head.toString().toByteArray())
        if (len > 0) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(256 * 1024)
                var left = len
                while (left > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw IOException("file shrank while sending")
                    out.write(buf, 0, n)
                    left -= n
                }
            }
        }
    }

    /** Reads exactly [limit] bytes of the request body, then reports end of stream. */
    private class BoundedInput(private val inner: InputStream, private var left: Long) : InputStream() {
        val total = left
        val received get() = total - left

        override fun read(): Int {
            if (left <= 0) return -1
            val b = inner.read()
            if (b < 0) throw IOException("Upload interrupted")
            left--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = inner.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw IOException("Upload interrupted")
            left -= n
            return n
        }
    }
}
