package com.elena.explorer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Checks the GitHub release for a newer build, downloads it and hands it to the system installer. */
object Updater {
    data class Info(val code: Int, val name: String, val url: String, val size: Long)

    data class UState(
        val checking: Boolean = false,
        val info: Info? = null,
        val upToDate: Boolean = false,
        val downloading: Boolean = false,
        val progress: Float = 0f,
        val error: String? = null,
    )

    val state = MutableStateFlow(UState())
    private var lastCheck = 0L
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun check(force: Boolean = false) {
        val s = state.value
        if (s.checking || s.downloading) return
        if (!force && System.currentTimeMillis() - lastCheck < 600_000 && s.error == null) return
        state.value = s.copy(checking = true, error = null)
        appScope.launch {
            try {
                val info = withContext(Dispatchers.IO) { fetch() }
                lastCheck = System.currentTimeMillis()
                val newer = info.code > BuildConfig.VERSION_CODE
                state.value = UState(info = if (newer) info else null, upToDate = !newer)
            } catch (e: Exception) {
                state.value = UState(error = "Cannot check for updates: ${e.message}")
            }
        }
    }

    /**
     * Reads the newest release tag from the web redirect of /releases/latest. The GitHub API is not
     * used because its anonymous limit is shared per IP and mobile networks hit HTTP 403 quickly.
     */
    private fun fetch(): Info {
        val client = http.newBuilder().followRedirects(false).build()
        val req = Request.Builder().url("https://github.com/shadowakira88-lgtm/elenaexplorer/releases/latest").build()
        client.newCall(req).execute().use { r ->
            val loc = r.header("Location") ?: throw IOException("HTTP ${r.code}")
            val tag = loc.trimEnd('/').substringAfterLast('/')
            val code = tag.substringAfterLast('.').toIntOrNull() ?: throw IOException("Bad version tag $tag")
            return Info(
                code, tag.removePrefix("v"),
                "https://github.com/shadowakira88-lgtm/elenaexplorer/releases/download/$tag/ElenaExplorer.apk", 0,
            )
        }
    }

    fun downloadAndInstall(ctx: Context) {
        val info = state.value.info ?: return
        if (state.value.downloading) return
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            toast("Allow \"Install unknown apps\" for Shadow Explorer, then tap Update again")
            try {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (e: Exception) {
            }
            return
        }
        state.value = state.value.copy(downloading = true, progress = 0f, error = null)
        appScope.launch {
            try {
                val f = withContext(Dispatchers.IO) { download(ctx, info) }
                state.value = state.value.copy(downloading = false)
                install(ctx, f)
            } catch (e: Exception) {
                AppLog.add("update", "self update ${info.name} failed", e)
                state.value = state.value.copy(downloading = false, error = "Download failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun download(ctx: Context, info: Info): File {
        val dir = File(ctx.cacheDir, "update")
        dir.deleteRecursively()
        dir.mkdirs()
        val out = File(dir, "ElenaExplorer.apk")
        http.newCall(Request.Builder().url(info.url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val body = r.body ?: throw IOException("Empty response")
            val total = if (body.contentLength() > 0) body.contentLength() else info.size
            var done = 0L
            var last = 0L
            body.byteStream().use { i ->
                out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = i.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (total > 0 && now - last > 150) {
                            last = now
                            state.value = state.value.copy(progress = (done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }
        return out
    }

    private fun install(ctx: Context, f: File) {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
