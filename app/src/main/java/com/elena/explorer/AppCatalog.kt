package com.elena.explorer

import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** How an Elena app is built for Windows: the release file, the tag prefix of Windows releases, and the name Windows lists it under. */
data class WinBuild(val asset: String, val tagPrefix: String, val match: String)

/** One Elena app. [repo] is "owner/repo", [asset] the APK name inside the GitHub release. */
data class CatApp(
    val name: String,
    val pkg: String,
    val repo: String,
    val asset: String,
    val desc: String,
    val win: WinBuild?,
)

object AppVer {
    private val num = Regex("\\d+")

    private fun nums(s: String): List<Long> = num.findAll(s).mapNotNull { it.value.toLongOrNull() }.toList()

    /**
     * Elena apps put the GitHub run number last in the release tag (v1.0.25, build-25, win-25) and
     * third in the version (1.0.25), so those two numbers are compared.
     */
    fun isNewer(tag: String, installed: String): Boolean {
        val r = nums(tag)
        val l = nums(installed)
        if (r.isEmpty() || l.isEmpty()) return show(tag) != installed
        val lv = if (l.size >= 3) l[2] else l.last()
        return r.last() > lv
    }

    fun show(tag: String): String = tag.removePrefix("v").removePrefix("win-")
}

/**
 * The list of Elena apps. It comes from apps.json in the elenainstaller repo (the same list the
 * Elena Installer app uses), with the last good copy cached and a built-in copy as the final fallback.
 */
object AppCatalog {
    const val INSTALLER_PKG = "com.elena.installer"
    const val SELF_PKG = "com.elena.explorer"
    private const val REMOTE =
        "https://raw.githubusercontent.com/shadowakira88-lgtm/elenainstaller/main/app/src/main/assets/apps.json"

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    // The web redirect of /releases/latest gives the newest tag without the GitHub API limit.
    private val noRedirect = http.newBuilder().followRedirects(false).build()

    val installer = CatApp(
        name = "Elena Installer",
        pkg = INSTALLER_PKG,
        repo = "shadowakira88-lgtm/elenainstaller",
        asset = "ElenaInstaller.apk",
        desc = "Installs and updates all Elena apps on that device",
        win = null,
    )

    private val builtIn = """
{"apps":[
{"name":"Shadow Explorer","pkg":"com.elena.explorer","repo":"shadowakira88-lgtm/elenaexplorer","asset":"ElenaExplorer.apk","desc":"File manager to browse and transfer files between devices","windows":{"asset":"ShadowExplorer.exe","tagPrefix":"win-","match":"Shadow Explorer"}},
{"name":"ElenaKodi","pkg":"com.elena.kodi","repo":"shadowakira88-lgtm/elenakodi","asset":"ElenaKodi.apk","desc":"Video player with addons, Stremio/Torrentio, VPN and subtitles"},
{"name":"ElenaLauncher","pkg":"com.elena.launcher","repo":"shadowakira88-lgtm/elenalauncher","asset":"ElenaLauncher.apk","desc":"Smart TV style launcher with VR mode"},
{"name":"FitGirl Workout","pkg":"com.abang.senaman","repo":"shadowakira88-lgtm/nurworkout","asset":"Senaman.apk","desc":"Workout app for phone and Android TV"},
{"name":"NurCalendar","pkg":"com.nur.calendar","repo":"shadowakira88-lgtm/nurcalander","asset":"NurCalendar.apk","desc":"Calendar app"},
{"name":"File Viewer","pkg":"com.elena.pdfviewer","repo":"shadowakira88-lgtm/pdfviewer","asset":"fileviewer.apk","desc":"PDF and file viewer","windows":{"asset":"FileViewer-Setup.exe","tagPrefix":"","match":"FileViewer"}}
]}
"""

    fun parse(text: String): List<CatApp> {
        val arr: JSONArray = JSONObject(text).getJSONArray("apps")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val w = o.optJSONObject("windows")
            CatApp(
                name = o.getString("name"),
                pkg = o.getString("pkg"),
                repo = o.getString("repo"),
                asset = o.getString("asset"),
                desc = o.optString("desc", ""),
                win = w?.let {
                    WinBuild(it.getString("asset"), it.optString("tagPrefix", ""), it.optString("match", o.getString("name")))
                },
            )
        }
    }

    private fun fetchRemote(cache: File): List<CatApp>? = try {
        val req = Request.Builder().url(REMOTE).header("Cache-Control", "no-cache").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                null
            } else {
                val text = r.body?.string().orEmpty()
                val list = parse(text)
                cache.writeText(text)
                list
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun readCache(cache: File): List<CatApp>? = try {
        if (cache.exists()) parse(cache.readText()) else null
    } catch (e: Exception) {
        null
    }

    /** Blocking. Does not include the installer itself. */
    fun load(): List<CatApp> {
        val cache = File(App.instance.filesDir, "apps_catalog.json")
        return fetchRemote(cache) ?: readCache(cache) ?: parse(builtIn)
    }

    /** Blocking. The newest release tag of [app]; for a Windows build the newest tag with the Windows prefix. */
    fun latestTag(app: CatApp, windows: Boolean): String {
        val prefix = if (windows) app.win?.tagPrefix.orEmpty() else ""
        if (prefix.isNotEmpty()) return latestWithPrefix(app.repo, prefix)
        val req = Request.Builder().url("https://github.com/${app.repo}/releases/latest").build()
        noRedirect.newCall(req).execute().use { r ->
            val loc = r.header("Location")
                ?: throw IOException(if (r.code == 404) "Repo not found" else "HTTP ${r.code}")
            val marker = "/releases/tag/"
            val i = loc.indexOf(marker)
            if (i < 0) throw IOException("No release yet")
            return Uri.decode(loc.substring(i + marker.length).trimEnd('/'))
        }
    }

    private fun latestWithPrefix(repo: String, prefix: String): String {
        // Windows releases are published as pre-releases next to many Android releases: the API lists enough of them.
        try {
            val req = Request.Builder().url("https://api.github.com/repos/$repo/releases?per_page=50")
                .header("Accept", "application/vnd.github+json").header("User-Agent", "ShadowExplorer").build()
            http.newCall(req).execute().use { r ->
                if (r.isSuccessful) {
                    val arr = JSONArray(r.body?.string().orEmpty())
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        if (o.optBoolean("draft")) continue
                        val t = o.optString("tag_name")
                        if (t.startsWith(prefix)) return t
                    }
                }
            }
        } catch (e: Exception) {
        }
        val req = Request.Builder().url("https://github.com/$repo/releases.atom").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val text = r.body?.string().orEmpty()
            for (m in Regex("/releases/tag/([^\"<\\s]+)").findAll(text)) {
                val t = Uri.decode(m.groupValues[1])
                if (t.startsWith(prefix)) return t
            }
        }
        throw IOException("No Windows release yet")
    }

    fun assetUrl(repo: String, tag: String, asset: String) =
        "https://github.com/$repo/releases/download/${Uri.encode(tag)}/$asset"

    /**
     * Blocking download with progress (0..1). The file is fetched in several parts at the same time:
     * some providers slow down every single connection to GitHub, and parallel parts add up.
     * Falls back to one plain connection when the server cannot do ranges.
     */
    fun download(url: String, out: File, onProgress: (Float) -> Unit) {
        out.parentFile?.mkdirs()
        out.delete()
        val probe = try {
            http.newCall(Request.Builder().url(url).header("Range", "bytes=0-0").build()).execute().use { r ->
                if (r.code == 206) {
                    val total = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1L
                    Pair(r.request.url.toString(), total)
                } else if (!r.isSuccessful) {
                    throw IOException("Download failed (HTTP ${r.code}), is that file in the release?")
                } else {
                    null
                }
            }
        } catch (e: IOException) {
            throw e
        }
        if (probe != null && probe.second > 4L * 1024 * 1024) {
            try {
                downloadParts(probe.first, probe.second, out, onProgress)
                return
            } catch (e: Exception) {
                AppLog.add("download", "parallel download failed, trying one connection", e)
                out.delete()
            }
        }
        downloadSingle(url, out, onProgress)
    }

    private fun downloadParts(url: String, total: Long, out: File, onProgress: (Float) -> Unit) {
        val parts = 6
        val done = java.util.concurrent.atomic.AtomicLong(0)
        val failure = java.util.concurrent.atomic.AtomicReference<Exception?>(null)
        java.io.RandomAccessFile(out, "rw").use { it.setLength(total) }
        val size = (total + parts - 1) / parts
        val threads = (0 until parts).map { p ->
            val from = p * size
            val to = minOf(total - 1, from + size - 1)
            Thread {
                try {
                    var pos = from
                    var tries = 0
                    while (pos <= to && failure.get() == null) {
                        try {
                            val req = Request.Builder().url(url).header("Range", "bytes=$pos-$to").build()
                            http.newCall(req).execute().use { r ->
                                if (r.code != 206) throw IOException("HTTP ${r.code}")
                                val body = r.body ?: throw IOException("Empty response")
                                java.io.RandomAccessFile(out, "rw").use { raf ->
                                    raf.seek(pos)
                                    val buf = ByteArray(128 * 1024)
                                    val input = body.byteStream()
                                    while (pos <= to) {
                                        val n = input.read(buf, 0, minOf(buf.size.toLong(), to - pos + 1).toInt())
                                        if (n < 0) throw IOException("Connection closed early")
                                        raf.write(buf, 0, n)
                                        pos += n
                                        done.addAndGet(n.toLong())
                                    }
                                }
                            }
                        } catch (e: IOException) {
                            if (++tries >= 4) throw e
                            Thread.sleep(1000L * tries)
                        }
                    }
                } catch (e: Exception) {
                    failure.compareAndSet(null, e)
                }
            }.apply { isDaemon = true; start() }
        }
        try {
            while (threads.any { it.isAlive }) {
                onProgress((done.get().toFloat() / total).coerceIn(0f, 1f))
                Thread.sleep(150)
            }
        } catch (e: InterruptedException) {
            failure.compareAndSet(null, IOException("Cancelled"))
            throw e
        }
        failure.get()?.let { throw it }
        if (done.get() < total) throw IOException("Download incomplete")
        onProgress(1f)
    }

    private fun downloadSingle(url: String, out: File, onProgress: (Float) -> Unit) {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Download failed (HTTP ${r.code}), is that file in the release?")
            val body = r.body ?: throw IOException("Empty response")
            val total = body.contentLength()
            var done = 0L
            var last = 0L
            body.byteStream().use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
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
    }
}
