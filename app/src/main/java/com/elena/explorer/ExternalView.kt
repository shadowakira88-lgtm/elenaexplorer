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

    fun handle(i: Intent?) {
        i ?: return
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
    val entries = remember(path) {
        val sibs = (f.parentFile?.listFiles()?.toList() ?: listOf(f))
            .filter { it.isFile && !it.name.startsWith(".") && Thumbs.kindOf(it.name) > 0 }
            .sortedBy { it.name.lowercase() }
            .map { FEntry(it.name, it.path, false, it.length(), it.lastModified()) }
        sibs
    }
    val idx = entries.indexOfFirst { it.path == path }
    if (idx < 0) {
        // Not a picture or a video: open it with whatever app can (same as the file menu does).
        androidx.compose.runtime.LaunchedEffect(path) {
            openFile(ctx, LocalSource, FEntry(f.name, f.path, false, f.length(), f.lastModified()))
            ExternalView.path = null
        }
        return
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            MediaViewer(LocalSource, entries, idx, true, onChanged = {
                Panes.a.refresh()
                Panes.b.refresh()
            }) { ExternalView.path = null }
        }
    }
}
