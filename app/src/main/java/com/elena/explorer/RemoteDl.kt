package com.elena.explorer

import android.content.Context
import android.media.MediaScannerConnection
import android.webkit.MimeTypeMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** One file that a paired phone (Shadow Browser) asked this phone to download. */
data class DlJob(
    val id: String,
    val url: String,
    val headers: Map<String, String>,
    /** Folder on this phone where the file is saved. */
    val dir: String,
    /** File name asked for by the sender, or null to take it from the server's answer. */
    val name: String?,
    val title: String,
    /** Extension to use when the server does not say what the file is (like "mp4"). */
    val hint: String?,
    /** Who asked (paired device name), shown in the list. */
    val from: String = "",
    val st: String = "queued", // queued running waiting paused done failed
    val done: Long = 0,
    val total: Long = 0,
    val speed: Long = 0,
    val err: String? = null,
    val note: String? = null,
    /** Final path once finished. */
    val path: String? = null,
    val etag: String? = null,
    val created: Long = System.currentTimeMillis(),
    /** "http" (a file link), "yt" (a video page, read by yt-dlp) or "torrent" (a magnet link, read by libtorrent). */
    val kind: String = "http",
    val fmt: String = "best",
    val subs: String = "",
    val alang: String = "",
    /** "torrent" only: which file inside the torrent to save (-1 = pick the biggest video automatically). */
    val fileIdx: Int = -1,
    /** "torrent" only: indexes of subtitle files inside the torrent to save next to the video ("3,7"). */
    val subFiles: String = "",
) {
    val active get() = st == "queued" || st == "running" || st == "waiting"
    val shownName get() = path?.let { File(it).name } ?: name ?: title

    fun toJson(withHeaders: Boolean): JSONObject {
        val o = JSONObject()
            .put("id", id).put("url", url).put("dir", dir).put("title", title).put("from", from)
            .put("st", st).put("done", done).put("total", total).put("speed", speed)
            .put("name", name ?: JSONObject.NULL).put("hint", hint ?: JSONObject.NULL)
            .put("err", err ?: JSONObject.NULL).put("note", note ?: JSONObject.NULL)
            .put("path", path ?: JSONObject.NULL).put("etag", etag ?: JSONObject.NULL)
            .put("created", created).put("kind", kind).put("fmt", fmt).put("subs", subs).put("alang", alang).put("fidx", fileIdx).put("sfi", subFiles)
        if (withHeaders) {
            val h = JSONObject()
            headers.forEach { (k, v) -> h.put(k, v) }
            o.put("headers", h)
        }
        return o
    }

    companion object {
        private fun JSONObject.str(k: String): String? = if (isNull(k) || !has(k)) null else getString(k)

        fun fromJson(o: JSONObject): DlJob {
            val hs = HashMap<String, String>()
            o.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> hs[k] = h.getString(k) } }
            return DlJob(
                id = o.optString("id").ifEmpty { UUID.randomUUID().toString().replace("-", "").take(12) },
                url = o.getString("url"), headers = hs, dir = o.getString("dir"),
                name = o.str("name"), title = o.optString("title", ""), hint = o.str("hint"),
                from = o.optString("from", ""), st = o.optString("st", "queued"),
                done = o.optLong("done"), total = o.optLong("total"), speed = o.optLong("speed"),
                err = o.str("err"), note = o.str("note"), path = o.str("path"), etag = o.str("etag"),
                created = o.optLong("created", System.currentTimeMillis()),
                kind = o.optString("kind", "http"), fmt = o.optString("fmt", "best"),
                subs = o.optString("subs", ""), alang = o.optString("alang", ""), fileIdx = o.optInt("fidx", -1), subFiles = o.optString("sfi", ""),
            )
        }
    }
}

internal class DlPermanent(msg: String) : Exception(msg)

/**
 * Direct downloads that other phones (Shadow Browser) ask this phone to do. This phone fetches the file itself,
 * keeps a hidden .part file next to the target and continues from it after a pause, a lost connection or a restart.
 */
object RemoteDl {
    val jobs = MutableStateFlow<List<DlJob>>(emptyList())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = ConcurrentHashMap<String, Job>()
    private val lock = Any()
    private lateinit var file: File
    private var dirty = false
    private var saving = false
    private const val MAX_RUNNING = 3

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "remote_dl.json")
        jobs.value = try {
            if (!file.exists()) {
                emptyList()
            } else {
                val a = JSONArray(file.readText())
                (0 until a.length()).mapNotNull {
                    try {
                        DlJob.fromJson(a.getJSONObject(it))
                    } catch (e: Exception) {
                        null
                    }
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
        // Whatever was running when the app stopped continues from its .part file.
        jobs.update { l -> l.map { if (it.active) it.copy(st = "queued", speed = 0, note = null) else it } }
        kick()
    }

    fun activeCount() = jobs.value.count { it.active }

    internal fun get(id: String) = jobs.value.firstOrNull { it.id == id }

    internal fun upd(id: String, f: DlJob.() -> DlJob) {
        jobs.update { l -> l.map { if (it.id == id) it.f() else it } }
        save()
    }

    private fun save() {
        synchronized(this) {
            dirty = true
            if (saving) return
            saving = true
        }
        scope.launch {
            while (true) {
                delay(1500)
                synchronized(this@RemoteDl) {
                    if (!dirty) {
                        saving = false
                        return@launch
                    }
                    dirty = false
                }
                try {
                    val a = JSONArray()
                    jobs.value.forEach { a.put(it.toJson(true)) }
                    file.writeText(a.toString())
                } catch (e: Exception) {
                }
            }
        }
    }

    // ---- called by the file server ----

    fun add(body: JSONObject, from: String): DlJob {
        val url = body.optString("url")
        val kind = when (body.optString("kind")) {
            "yt" -> "yt"
            "torrent" -> "torrent"
            else -> "http"
        }
        if (kind == "torrent") {
            if (!url.startsWith("magnet:")) throw SourceException("Not a magnet link", 400)
        } else if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw SourceException("Not a web address", 400)
        }
        val dir = body.optString("dir")
        if (dir.isBlank()) throw SourceException("Missing folder", 400)
        val f = LocalSource.jail(dir) // throws when the folder is outside the storage area
        if (f.exists() && !f.isDirectory) throw SourceException("That is a file, not a folder", 409)
        val hs = HashMap<String, String>()
        body.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> hs[k] = h.getString(k) } }
        val name = body.optString("name").takeIf { it.isNotBlank() }?.let { safeName(it) }
        val job = DlJob(
            id = UUID.randomUUID().toString().replace("-", "").take(12),
            url = url, headers = hs, dir = f.path, name = name,
            title = body.optString("title"), hint = body.optString("hint").takeIf { it.isNotBlank() },
            from = from, kind = kind,
            fmt = body.optString("fmt", "best").ifBlank { "best" },
            subs = body.optString("subs", ""), alang = body.optString("alang", ""),
            fileIdx = body.optInt("fileIdx", -1),
            subFiles = body.optJSONArray("subIdx")?.let { a -> (0 until a.length()).joinToString(",") { a.optInt(it, -1).toString() } } ?: "",
        )
        jobs.update { listOf(job) + it }
        save()
        kick()
        return job
    }

    fun pause(id: String) {
        val j = get(id) ?: throw SourceException("Unknown download", 404)
        if (j.active) upd(id) { copy(st = "paused", speed = 0, note = null) }
        running[id]?.cancel()
    }

    fun resume(id: String) {
        val j = get(id) ?: throw SourceException("Unknown download", 404)
        if (j.st == "paused" || j.st == "failed") {
            upd(id) { copy(st = "queued", err = null, note = null) }
            kick()
        }
    }

    /** Stops the download, removes it from the list and deletes the unfinished .part file. */
    fun cancel(id: String) {
        val j = get(id) ?: return
        running[id]?.cancel()
        jobs.update { l -> l.filter { it.id != id } }
        save()
        if (j.kind == "torrent") RemoteTorrentDl.forget(id, deleteFiles = j.st != "done")
        if (j.st != "done" && j.kind != "torrent") scope.launch {
            File(j.dir, ".shadow-$id.part").delete()
            File(j.dir, ".shadow-$id.work").deleteRecursively()
        }
    }

    fun clearFinished() {
        jobs.update { l -> l.filter { it.st != "done" } }
        save()
    }

    fun toJsonList(): JSONArray {
        val a = JSONArray()
        jobs.value.forEach { a.put(it.toJson(false)) }
        return a
    }

    // ---- running ----

    private fun kick() {
        synchronized(lock) {
            var free = MAX_RUNNING - running.size
            val queue = jobs.value.filter { it.st == "queued" && !running.containsKey(it.id) }.sortedBy { it.created }
            for (item in queue) {
                if (free <= 0) break
                val j = scope.launch(start = CoroutineStart.LAZY) { runJob(item.id) }
                running[item.id] = j
                j.invokeOnCompletion {
                    running.remove(item.id)
                    kick()
                }
                j.start()
                free--
            }
        }
        if (activeCount() > 0) {
            try {
                ExplorerService.start(App.instance)
            } catch (e: Exception) {
            }
        }
    }

    private suspend fun runJob(id: String) {
        var fails = 0
        var lastDone = -1L
        while (true) {
            currentCoroutineContext().ensureActive()
            val j = get(id) ?: return
            if (!j.active) return
            upd(id) { copy(st = "running", err = null, note = null) }
            try {
                when (j.kind) {
                    "yt" -> RemoteYt.run(id)
                    "torrent" -> RemoteTorrentDl.run(id)
                    else -> fetch(id)
                }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: DlPermanent) {
                upd(id) { copy(st = "failed", err = e.message, speed = 0, note = null) }
                return
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                AppLog.add("dl", "download ${j.url} failed, try $fails", e)
                val cur = get(id) ?: return
                if (cur.done > lastDone) {
                    fails = 0
                    lastDone = cur.done
                }
                fails++
                if (fails > 20) {
                    upd(id) { copy(st = "failed", err = "Stopped after many failed tries: ${e.message}", speed = 0, note = null) }
                    return
                }
                val wait = minOf(60, 2 shl minOf(fails, 5))
                upd(id) { copy(st = "waiting", note = "Connection problem, trying again in ${wait}s", err = e.message, speed = 0) }
                delay(wait * 1000L)
            }
        }
    }

    private fun httpMessage(code: Int): String = when (code) {
        401, 403 -> "The site refused the download ($code). The link may only work on the phone that opened the page, or it has expired. Start it again from Shadow Browser."
        404, 410 -> "The file is no longer there ($code). The link has expired. Start it again from Shadow Browser."
        else -> "The site answered with error $code"
    }

    private const val PARTS = 6
    private const val MIN_PARALLEL = 8L * 1024 * 1024

    private fun baseReq(j: DlJob, range: String?): Request.Builder {
        val rb = Request.Builder().url(j.url)
        for ((k, v) in j.headers) {
            if (k.equals("Cookie-Page", true) || k.equals("Range", true) || k.equals("Host", true)) continue
            rb.header(k, v)
        }
        if (range != null) rb.header("Range", range)
        return rb
    }

    /**
     * Big files come in 6 parts at the same time: many providers slow down every single connection but not
     * several together. The position of every part is kept in a .pos file, so pause and retry continue
     * where they stopped. Returns false when the normal single connection should be used (small file, no
     * range support, or an older single-connection download that is being resumed).
     */
    private suspend fun fetchParallel(id: String, j: DlJob, dir: File, part: File): Boolean {
        val posFile = File(dir, ".shadow-${j.id}.pos")
        val from = LongArray(PARTS)
        val to = LongArray(PARTS)
        val pos = java.util.concurrent.atomic.AtomicLongArray(PARTS)
        val total: Long
        var cd: String? = null
        var murl: okhttp3.HttpUrl? = null
        var mime: String? = null
        if (posFile.exists()) {
            val o = try { JSONObject(posFile.readText()) } catch (e: Exception) { null }
            if (o == null || !part.exists()) {
                posFile.delete()
                return false
            }
            total = o.getLong("total")
            val a = o.getJSONArray("pos")
            for (i in 0 until PARTS) pos.set(i, a.getLong(i))
            cd = o.optString("cd").ifEmpty { null }
            mime = o.optString("mime").ifEmpty { null }
            murl = o.optString("url").ifEmpty { null }?.let { it.toHttpUrlOrNull() }
        } else {
            if (part.exists() && part.length() > 0) return false
            val probe = withContext(Dispatchers.IO) {
                val call = client.newCall(baseReq(j, "bytes=0-0").build())
                val reg = currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
                try {
                    call.execute().use { r ->
                        if (r.code != 206) return@use null
                        val t = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L
                        val ct = r.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                        if (t < MIN_PARALLEL || ct == "text/html") return@use null
                        val etag = r.header("ETag")?.takeIf { !it.startsWith("W/") } ?: r.header("Last-Modified")
                        arrayOf<Any?>(t, etag, r.header("Content-Disposition"), r.request.url, ct)
                    }
                } catch (e: IOException) {
                    null
                } finally {
                    reg?.dispose()
                }
            } ?: return false
            total = probe[0] as Long
            cd = probe[2] as String?
            murl = probe[3] as okhttp3.HttpUrl
            mime = probe[4] as String?
            val name = j.name ?: nameFromHeaders(cd, murl, j.title, mime, j.hint)
            upd(id) { copy(total = total, etag = probe[1] as String?, done = 0, path = null, title = if (title.isBlank()) name else title, note = null) }
            withContext(Dispatchers.IO) { java.io.RandomAccessFile(part, "rw").use { it.setLength(total) } }
            for (i in 0 until PARTS) pos.set(i, i * ((total + PARTS - 1) / PARTS))
        }
        val size = (total + PARTS - 1) / PARTS
        for (i in 0 until PARTS) {
            from[i] = i * size
            to[i] = minOf(total - 1, from[i] + size - 1)
        }
        fun save() {
            try {
                val arr = JSONArray()
                for (i in 0 until PARTS) arr.put(pos.get(i))
                posFile.writeText(
                    JSONObject().put("total", total).put("pos", arr).put("cd", cd ?: "").put("mime", mime ?: "")
                        .put("url", murl?.toString() ?: "").toString(),
                )
            } catch (e: Exception) {
            }
        }
        fun doneBytes(): Long {
            var d = 0L
            for (i in 0 until PARTS) d += pos.get(i) - from[i]
            return d
        }
        save()
        val etag = get(id)?.etag
        try {
            coroutineScope {
                val workers = (0 until PARTS).map { i ->
                    async(Dispatchers.IO) {
                        var tries = 0
                        while (pos.get(i) <= to[i]) {
                            currentCoroutineContext().ensureActive()
                            val rb = baseReq(j, "bytes=${pos.get(i)}-${to[i]}")
                            etag?.let { rb.header("If-Range", it) }
                            val call = client.newCall(rb.build())
                            val reg = currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
                            try {
                                call.execute().use { r ->
                                    if (r.code == 200) {
                                        posFile.delete()
                                        part.delete()
                                        throw DlPermanent("The file changed on the server. Start it again from Shadow Browser.")
                                    }
                                    if (r.code != 206) {
                                        if (r.code in 400..499 && r.code != 408 && r.code != 429) throw DlPermanent(httpMessage(r.code))
                                        throw IOException("HTTP ${r.code}")
                                    }
                                    val body = r.body ?: throw IOException("Empty answer")
                                    java.io.RandomAccessFile(part, "rw").use { raf ->
                                        raf.seek(pos.get(i))
                                        val buf = ByteArray(128 * 1024)
                                        val inp = body.byteStream()
                                        while (pos.get(i) <= to[i]) {
                                            val n = inp.read(buf, 0, minOf(buf.size.toLong(), to[i] - pos.get(i) + 1).toInt())
                                            if (n < 0) throw IOException("The connection closed early")
                                            raf.write(buf, 0, n)
                                            pos.addAndGet(i, n.toLong())
                                        }
                                    }
                                }
                                tries = 0
                            } catch (e: IOException) {
                                currentCoroutineContext().ensureActive()
                                if (++tries >= 4) throw e
                                delay(1000L * tries)
                            } finally {
                                reg?.dispose()
                            }
                        }
                    }
                }
                val ticker = launch {
                    var lastT = System.currentTimeMillis()
                    var lastB = doneBytes()
                    var saved = lastT
                    while (true) {
                        delay(700)
                        val now = System.currentTimeMillis()
                        val d = doneBytes()
                        val sp = (d - lastB) * 1000 / maxOf(1, now - lastT)
                        upd(id) { copy(done = d, speed = sp) }
                        lastT = now
                        lastB = d
                        if (now - saved > 2000) {
                            save()
                            saved = now
                        }
                    }
                }
                workers.awaitAll()
                ticker.cancel()
            }
        } finally {
            save()
        }
        if (doneBytes() < total) throw IOException("The connection closed early (${fmtSize(doneBytes())} of ${fmtSize(total)})")
        posFile.delete()
        upd(id) { copy(done = total, speed = 0) }
        val fin = get(id) ?: j
        finish(id, dir, part, fin, cd, murl ?: j.url.let { it.toHttpUrlOrNull()!! }, mime)
        return true
    }

    private suspend fun fetch(id: String) {
        val j = get(id) ?: return
        if (Prefs.readOnly) throw DlPermanent("This phone is in read-only mode")
        if (!Perm.hasAllFiles()) throw DlPermanent("All files access is OFF on this phone. Open Shadow Explorer on it and tap Allow file access.")
        val dir = try {
            LocalSource.jail(j.dir)
        } catch (e: SourceException) {
            throw DlPermanent(e.message ?: "This folder is not allowed")
        }
        dir.mkdirs()
        if (!dir.isDirectory || !dir.canWrite()) throw DlPermanent("Cannot write to ${dir.path}")
        val part = File(dir, ".shadow-${j.id}.part")
        if (fetchParallel(id, j, dir, part)) return
        var have = if (part.exists()) part.length() else 0L
        val rb = Request.Builder().url(j.url)
        for ((k, v) in j.headers) {
            if (k.equals("Cookie-Page", true) || k.equals("Range", true) || k.equals("Host", true)) continue
            rb.header(k, v)
        }
        if (have > 0) {
            rb.header("Range", "bytes=$have-")
            j.etag?.let { rb.header("If-Range", it) }
        }
        val call = client.newCall(rb.build())
        val reg = currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { r ->
                if (r.code == 416) {
                    val total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L
                    if (have > 0 && total == have) {
                        finish(id, dir, part, j, r.header("Content-Disposition"), r.request.url, r.header("Content-Type"))
                        return
                    }
                    part.delete()
                    throw IOException("The file changed on the server, starting again")
                }
                if (r.code in 400..499 && r.code != 408 && r.code != 429) throw DlPermanent(httpMessage(r.code))
                if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                val ctype = r.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                if (ctype == "text/html" && (j.hint == "mp4" || j.name?.substringAfterLast('.', "")?.length in 2..4)) {
                    throw DlPermanent("The link gave a web page, not a file. It has probably expired. Start it again from Shadow Browser.")
                }
                val body = r.body ?: throw IOException("Empty answer")
                val append = r.code == 206 && have > 0
                if (!append) {
                    part.delete()
                    have = 0
                }
                val total = if (r.code == 206) {
                    r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L
                } else {
                    body.contentLength()
                }
                val etag = r.header("ETag")?.takeIf { !it.startsWith("W/") } ?: r.header("Last-Modified")
                val name = j.name ?: nameFromHeaders(r.header("Content-Disposition"), r.request.url, j.title, ctype, j.hint)
                upd(id) { copy(total = maxOf(total, 0L), etag = etag, done = have, path = null, title = if (title.isBlank()) name else title, note = null) }
                var done = have
                var lastT = System.currentTimeMillis()
                var lastB = done
                FileOutputStream(part, append).use { out ->
                    body.byteStream().use { inp ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            if (now - lastT >= 700) {
                                val sp = (done - lastB) * 1000 / maxOf(1, now - lastT)
                                upd(id) { copy(done = done, speed = sp) }
                                lastT = now
                                lastB = done
                            }
                        }
                    }
                }
                if (total > 0 && done != total) throw IOException("The connection closed early (${fmtSize(done)} of ${fmtSize(total)})")
                upd(id) { copy(done = done, speed = 0) }
                finish(id, dir, part, j, r.header("Content-Disposition"), r.request.url, ctype)
            }
        } finally {
            reg?.dispose()
        }
    }

    private fun finish(id: String, dir: File, part: File, j: DlJob, cd: String?, url: okhttp3.HttpUrl, mime: String?) {
        val name = j.name ?: nameFromHeaders(cd, url, j.title, mime, j.hint)
        val dst = uniqueFile(dir, name)
        if (!part.renameTo(dst)) {
            part.copyTo(dst, overwrite = true)
            part.delete()
        }
        try {
            MediaScannerConnection.scanFile(App.instance, arrayOf(dst.path), null, null)
        } catch (e: Exception) {
        }
        upd(id) { copy(st = "done", done = dst.length(), total = dst.length(), speed = 0, path = dst.path, note = null, err = null) }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.').takeIf { it > 0 }
        val base = if (dot != null) name.substring(0, dot) else name
        val ext = if (dot != null) name.substring(dot) else ""
        var i = 1
        while (f.exists()) {
            f = File(dir, "$base ($i)$ext")
            i++
        }
        return f
    }

    private fun safeName(n: String): String {
        val s = n.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trim('.').take(150)
        return s.ifBlank { "file" }
    }

    private fun nameFromHeaders(cd: String?, url: okhttp3.HttpUrl, title: String, mime: String?, hint: String?): String {
        var name: String? = null
        if (cd != null) {
            Regex("filename\\*\\s*=\\s*[^']*'[^']*'([^;]+)", RegexOption.IGNORE_CASE).find(cd)?.let {
                name = try { URLDecoder.decode(it.groupValues[1].trim().trim('"'), "UTF-8") } catch (e: Exception) { null }
            }
            if (name == null) {
                Regex("filename\\s*=\\s*\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(cd)?.let { name = it.groupValues[1].trim() }
            }
        }
        if (name.isNullOrBlank()) {
            val seg = url.pathSegments.lastOrNull { it.isNotBlank() }
            name = seg?.let { try { URLDecoder.decode(it, "UTF-8") } catch (e: Exception) { it } }
        }
        var n = safeName(name ?: title)
        if (!n.substringAfterLast('.', "").let { it.length in 1..5 }) {
            val ext = mime?.substringBefore(';')?.trim()?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            val base = if (title.isNotBlank() && (n == "file" || !n.contains('.'))) safeName(title) else n
            val use = if (ext != null && ext != "bin") ext else hint
            n = if (use != null) "$base.$use" else base
        }
        return n
    }
}
