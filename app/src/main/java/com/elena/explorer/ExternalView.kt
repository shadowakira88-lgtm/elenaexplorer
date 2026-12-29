package com.elena.explorer

import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import java.io.File

/** Another Elena app (Shadow Browser) asks to open a file of this phone in the viewer: action com.elena.explorer.VIEW, extra "path". */
object ExternalView {
    var path by mutableStateOf<String?>(null)

    /** Mime type of a file sent by another app (so a name without an extension still opens as a picture or a video). */
    var mime: String? = null

    fun handle(i: Intent?) {
        i ?: return
        if (i.action == Intent.ACTION_VIEW) {
            val u = i.data ?: return
            i.action = null
            mime = i.type
            when (u.scheme) {
                "file" -> u.path?.let { if (File(it).isFile) path = it else toast("The file is no longer there") }
                "http", "https" -> path = u.toString()
                else -> {
                    var real: String? = null
                    try {
                        App.instance.contentResolver.query(u, arrayOf("_data"), null, null, null)?.use { c ->
                            if (c.moveToFirst()) real = c.getString(0)
                        }
                    } catch (e: Exception) {
                    }
                    path = if (real != null && File(real!!).isFile) real else u.toString()
                }
            }
            return
        }
        if (i.action != "com.elena.explorer.VIEW") return
        val p = i.getStringExtra("path")
        i.action = null
        if (p.isNullOrBlank()) return
        if (File(p).isFile) path = p else toast("The file is no longer there")
    }
}

@Composable
fun ExternalViewer(path: String) {
    val ctx = LocalContext.current
    val f = File(path)
    val activity = ctx as? android.app.Activity
    // This page was asked for by another app: going back closes Shadow Explorer and returns to that app.
    val done = { ExternalView.path = null; activity?.finish(); Unit }
    val remote = path.startsWith("content://") || path.startsWith("http://") || path.startsWith("https://")
    val entries = remember(path) {
        if (remote) {
            var n = try {
                if (path.startsWith("content://")) {
                    var nm: String? = null
                    ctx.contentResolver.query(android.net.Uri.parse(path), arrayOf("_display_name"), null, null, null)?.use { c -> if (c.moveToFirst()) nm = c.getString(0) }
                    nm
                } else android.net.Uri.parse(path).lastPathSegment
            } catch (e: Exception) {
                null
            } ?: "video"
            if (Thumbs.kindOf(n) == 0) n += if (ExternalView.mime?.startsWith("image") == true) ".jpg" else ".mp4"
            listOf(FEntry(n, path, false, 0L, 0L))
        } else {
        val sibs = (f.parentFile?.listFiles()?.toList() ?: listOf(f))
            .filter { it.isFile && !it.name.startsWith(".") && Thumbs.kindOf(it.name) > 0 }
            .sortedBy { it.name.lowercase() }
            .map { FEntry(it.name, it.path, false, it.length(), it.lastModified()) }
        sibs
        }
    }
    val idx = entries.indexOfFirst { it.path == path }
    if (idx < 0) {
        // Not a picture or a video: open it with whatever app can (same as the file menu does).
        androidx.compose.runtime.LaunchedEffect(path) {
            openFile(ctx, LocalSource, FEntry(f.name, f.path, false, f.length(), f.lastModified()))
            done()
        }
        return
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            MediaViewer(LocalSource, entries, idx, true, onChanged = {
                Panes.a.refresh()
                Panes.b.refresh()
            }) { done() }
        }
    }
}
