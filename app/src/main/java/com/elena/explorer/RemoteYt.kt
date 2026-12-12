package com.elena.explorer

import android.content.Context
import android.media.MediaScannerConnection
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import java.io.File
import java.io.IOException
import java.net.URI

/** yt-dlp engine: downloads the video of a web page (YouTube, Instagram, TikTok, 1000+ sites) for a paired phone. */
object RemoteYt {
    @Volatile
    private var ready = false

    @Volatile
    private var error: String? = null

    fun init(ctx: Context) {
        Thread {
            try {
                YoutubeDL.getInstance().init(ctx)
                FFmpeg.getInstance().init(ctx)
                ready = true
                autoUpdate(ctx)
            } catch (e: Throwable) {
                error = e.message ?: e.toString()
                AppLog.add("yt", "engine failed to start", e)
            }
        }.start()
    }

    /** Sites change often, so the engine refreshes itself about every 3 days when it is used. */
    private fun autoUpdate(ctx: Context) {
        try {
            val sp = ctx.getSharedPreferences("yt", Context.MODE_PRIVATE)
            if (System.currentTimeMillis() - sp.getLong("last_update", 0) < 3L * 24 * 3600 * 1000) return
            YoutubeDL.getInstance().updateYoutubeDL(ctx)
            sp.edit().putLong("last_update", System.currentTimeMillis()).apply()
        } catch (e: Throwable) {
        }
    }

    private suspend fun awaitReady() {
        var n = 0
        while (!ready) {
            error?.let { throw DlPermanent("The video downloader failed to start on this phone: $it") }
            delay(500)
            if (++n > 240) throw IOException("The video downloader is still starting")
        }
    }

    private val speedRe = Regex("at\\s+~?\\s*([\\d.]+)\\s*([KMGT]?i?B)/s")
    private val sizeRe = Regex("of\\s+~?\\s*([\\d.]+)\\s*([KMGT]?i?B)")

    private fun toBytes(v: String, u: String): Long {
        val n = v.toDoubleOrNull() ?: return 0
        val mult = when (u.uppercase().firstOrNull()) {
            'K' -> 1024.0
            'M' -> 1024.0 * 1024
            'G' -> 1024.0 * 1024 * 1024
            'T' -> 1024.0 * 1024 * 1024 * 1024
            else -> 1.0
        }
        return (n * mult).toLong()
    }

    private fun finished(f: File): Boolean {
        val n = f.name
        return f.isFile && f.length() > 0 && !n.endsWith(".part") && !n.endsWith(".ytdl") && !n.endsWith(".temp") &&
            !n.endsWith(".tmp") && !Regex("\\.f\\d+\\.").containsMatchIn(n) && !n.endsWith(".txt")
    }

    private fun hostOf(u: String): String = try { URI(u).host ?: u } catch (e: Exception) { u }

    /** The browser's cookies (the person's own login on that phone) in the format yt-dlp reads. */
    private fun cookieFile(page: String, header: String?): File? {
        if (header.isNullOrBlank()) return null
        return try {
            val host = hostOf(page).removePrefix("m.").removePrefix("mobile.")
            val f = File(App.instance.cacheDir, "cookies_" + host.replace(Regex("[^A-Za-z0-9.]"), "_") + ".txt")
            val sb = StringBuilder("# Netscape HTTP Cookie File\n")
            for (part in header.split(";")) {
                val kv = part.trim()
                val i = kv.indexOf('=')
                if (i <= 0) continue
                sb.append(".$host\tTRUE\t/\tTRUE\t2147483647\t${kv.substring(0, i)}\t${kv.substring(i + 1)}\n")
            }
            f.writeText(sb.toString())
            f
        } catch (e: Exception) {
            null
        }
    }

    /** Turns a yt-dlp failure into a short message. Returns null if it is worth retrying. */
    private fun classify(msg: String): String? {
        val line = msg.lines().lastOrNull { it.contains("ERROR", ignoreCase = true) }?.substringAfter("ERROR:")?.trim()
            ?: msg.lines().lastOrNull { it.isNotBlank() }?.trim() ?: msg
        val m = msg.lowercase()
        val trimmed = line.substringBefore("; please report")
        val short = if (trimmed.length > 220) trimmed.take(220) + "..." else trimmed
        return when {
            "keyerror" in m || "an extractor error has occurred" in m ->
                "This site gave the downloader a page it cannot read, because it only trusts a real browser."
            "impersonat" in m && ("connection reset" in m || "connection abort" in m) ->
                "This site cut the connection because the downloader does not look like a real browser."
            "unable to download webpage" in m && ("http error 403" in m || "forbidden" in m) ->
                "The site refused the downloader (403). The page may need the browser's login or only works on the phone that opened it."
            "unsupported url" in m -> "No downloadable video was found on this page."
            "login required" in m || "sign in" in m || "log in" in m || "private video" in m || "requiring login" in m ||
                "rate-limit reached" in m || "empty media response" in m ->
                "This needs a login. Log in to the site in Shadow Browser (keep 'Use my login' ON) and start the download again."
            "video unavailable" in m || "not available" in m || "has been removed" in m || "no video formats" in m ||
                "requested format is not available" in m || "is not a valid url" in m -> short
            "unable to extract" in m -> "$short (the site may have changed, the engine updates itself every few days)"
            else -> null
        }
    }

    suspend fun run(id: String) {
        awaitReady()
        val j = RemoteDl.get(id) ?: return
        if (Prefs.readOnly) throw DlPermanent("This phone is in read-only mode")
        if (!Perm.hasAllFiles()) throw DlPermanent("All files access is OFF on this phone. Open Shadow Explorer on it and tap Allow file access.")
        val dir = try {
            LocalSource.jail(j.dir)
        } catch (e: SourceException) {
            throw DlPermanent(e.message ?: "This folder is not allowed")
        }
        dir.mkdirs()
        if (!dir.isDirectory || !dir.canWrite()) throw DlPermanent("Cannot write to ${dir.path}")
        val work = File(dir, ".shadow-${j.id}.work")
        work.mkdirs()
        val pid = "rdl-$id"
        val page = j.headers["Cookie-Page"] ?: j.url
        val youtube = hostOf(page).lowercase().let { it.contains("youtube.") || it.contains("youtu.be") }
        AppLog.add("yt", "start ${j.url} fmt=${j.fmt}")

        fun build(noUa: Boolean): YoutubeDLRequest {
            val req = YoutubeDLRequest(j.url)
            req.addOption("--verbose")
            req.addOption("--no-playlist")
            req.addOption("--newline")
            req.addOption("--no-mtime")
            req.addOption("--windows-filenames")
            req.addOption("--retries", "10")
            req.addOption("--fragment-retries", "10")
            req.addOption("--socket-timeout", "30")
            req.addOption("-N", "4")
            req.addOption("--cache-dir", File(App.instance.noBackupFilesDir, "ytcache").also { it.mkdirs() }.path)
            req.addOption("-o", File(work, "%(title).100s [%(id)s].%(ext)s").absolutePath)
            val ba = if (j.alang.isNotEmpty()) "ba[language=${j.alang}]/ba" else "ba"
            val fmt = j.fmt
            when {
                fmt == "audio" -> {
                    req.addOption("-f", "$ba/b")
                    req.addOption("-x")
                    req.addOption("--audio-format", "mp3")
                    req.addOption("--audio-quality", "0")
                }
                fmt.startsWith("h:") -> {
                    val h = fmt.removePrefix("h:").toIntOrNull() ?: 720
                    req.addOption("-f", "bv*[height<=$h]+$ba/b[height<=$h]/b")
                    req.addOption("-S", "res,vcodec:h264,acodec:m4a")
                    req.addOption("--merge-output-format", "mp4")
                }
                else -> {
                    req.addOption("-f", "bv*+$ba/b")
                    req.addOption("-S", "res,vcodec:h264,acodec:m4a")
                    req.addOption("--merge-output-format", "mp4")
                }
            }
            if (j.subs.isNotEmpty()) {
                req.addOption("--write-subs")
                req.addOption("--write-auto-subs")
                req.addOption("--sub-langs", j.subs)
                req.addOption("--convert-subs", "srt")
            }
            j.headers["Referer"]?.let { req.addOption("--referer", it) }
            cookieFile(page, j.headers["Cookie"])?.let { req.addOption("--cookies", it.path) }
            if (!noUa && !youtube) j.headers["User-Agent"]?.let { req.addOption("--user-agent", it) }
            return req
        }

        var lastUpdate = 0L
        val job = currentCoroutineContext()[Job]
        val reg = job?.invokeOnCompletion {
            try {
                YoutubeDL.getInstance().destroyProcessById(pid)
            } catch (e: Exception) {
            }
        }
        try {
            var last: Throwable? = null
            for (noUa in listOf(false, true)) {
                if (noUa && youtube) break
                if (job?.isActive == false) break
                try {
                    YoutubeDL.getInstance().execute(build(noUa), pid) { progress, _, line ->
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate < 700) return@execute
                        lastUpdate = now
                        val size = sizeRe.find(line)?.let { toBytes(it.groupValues[1], it.groupValues[2]) } ?: 0L
                        val speed = speedRe.find(line)?.let { toBytes(it.groupValues[1], it.groupValues[2]) } ?: 0L
                        val p = if (progress < 0) 0f else (progress / 100f).coerceIn(0f, 1f)
                        val merging = line.contains("[Merger]") || line.contains("[ExtractAudio]") || line.contains("[VideoConvertor]") || line.contains("[Fixup")
                        RemoteDl.upd(id) {
                            copy(
                                done = if (size > 0) (size * p).toLong() else done,
                                total = if (size > 0) size else total,
                                speed = speed,
                                note = if (merging) "Merging..." else null,
                            )
                        }
                    }
                    last = null
                    break
                } catch (e: Throwable) {
                    last = e
                    val m = (e.message ?: "").lowercase()
                    val is403 = "unable to download webpage" in m && ("http error 403" in m || "forbidden" in m)
                    AppLog.add("yt", "attempt noUa=$noUa failed:\n${e.message}")
                    if (!is403) break
                }
            }
            last?.let { e ->
                currentCoroutineContext().ensureActive()
                val msg = e.message ?: e.toString()
                val perm = classify(msg)
                if (perm != null) throw DlPermanent(perm)
                throw IOException(msg.lines().lastOrNull { it.isNotBlank() } ?: msg)
            }
        } finally {
            reg?.dispose()
        }
        currentCoroutineContext().ensureActive()

        val outs = work.listFiles()?.filter { finished(it) }.orEmpty().sortedBy { it.name }
        if (outs.isEmpty()) throw DlPermanent("The downloader did not produce a file for this link.")
        val saved = ArrayList<File>()
        for (f in outs) {
            val clean = f.name.replace(Regex(" \\[[^\\]]+\\](\\.[A-Za-z0-9]+)$"), "$1")
            var dst = File(dir, clean)
            var i = 1
            while (dst.exists()) {
                dst = File(dir, clean.substringBeforeLast('.') + " ($i)." + clean.substringAfterLast('.', ""))
                i++
            }
            if (!f.renameTo(dst)) {
                f.copyTo(dst, overwrite = true)
                f.delete()
            }
            saved.add(dst)
        }
        work.deleteRecursively()
        try {
            MediaScannerConnection.scanFile(App.instance, saved.map { it.path }.toTypedArray(), null, null)
        } catch (e: Exception) {
        }
        val total = saved.sumOf { it.length() }
        RemoteDl.upd(id) { copy(st = "done", done = total, total = total, speed = 0, path = saved[0].path, note = null, err = null) }
    }
}
