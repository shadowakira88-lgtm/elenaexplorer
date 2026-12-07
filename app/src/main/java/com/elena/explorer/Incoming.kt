package com.elena.explorer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Files other apps send to Shadow Explorer through the Share menu; the user picks the folder to put them in. */
object Incoming {
    var uris by mutableStateOf<List<Uri>>(emptyList())
    var saving by mutableStateOf(false)
    var lastError by mutableStateOf<String?>(null)

    fun handle(i: Intent?) {
        i ?: return
        val list = ArrayList<Uri>()
        when (i.action) {
            Intent.ACTION_SEND -> uriOf(i)?.let { list.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> list.addAll(urisOf(i))
        }
        if (list.isNotEmpty()) {
            uris = list
            i.action = null
        }
    }

    @Suppress("DEPRECATION")
    private fun uriOf(i: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else i.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun urisOf(i: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)) ?: emptyList()

    private fun nameAndSize(ctx: Context, u: Uri): Pair<String, Long> {
        var name: String? = null
        var size = -1L
        try {
            ctx.contentResolver.query(u, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) name = c.getString(ni)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (e: Exception) {
        }
        val n = (name ?: u.lastPathSegment ?: "file").substringAfterLast('/').replace(Regex("[\\\\:*?\"<>|]"), "_")
        return n to size
    }

    fun save(ctx: Context, dst: FileSource, dir: String, done: () -> Unit) {
        val list = uris
        if (list.isEmpty() || saving) return
        saving = true
        lastError = null
        appScope.launch {
            var ok = 0
            try {
                for ((i, u) in list.withIndex()) {
                    val (name, _) = nameAndSize(ctx, u)
                    toast("Saving ${i + 1}/${list.size}: $name")
                    try {
                        withContext(Dispatchers.IO) {
                            val tmpDir = File(ctx.cacheDir, "incoming").also { it.mkdirs() }
                            val tmp = File(tmpDir, "f$i")
                            try {
                                (ctx.contentResolver.openInputStream(u) ?: throw SourceException("Cannot read $name", 404)).use { inp ->
                                    tmp.outputStream().use { o -> inp.copyTo(o, 256 * 1024) }
                                }
                                var target = joinPath(dir, name)
                                if (dst.stat(target) != null) target = uniqueName(dst, dir, name)
                                // a connection that sat idle may be dead: try once more on a fresh one
                                var attempt = 0
                                while (true) {
                                    try {
                                        tmp.inputStream().use { dst.write(target, tmp.length(), System.currentTimeMillis(), it) }
                                        break
                                    } catch (e: Exception) {
                                        attempt++
                                        if (attempt >= 2) throw e
                                        try {
                                            dst.list(dir)
                                        } catch (x: Exception) {
                                        }
                                    }
                                }
                            } finally {
                                tmp.delete()
                            }
                        }
                        ok++
                    } catch (e: Exception) {
                        lastError = "Could not save $name: ${e.message ?: e.toString()}"
                        toast("Failed: $name - ${e.message}")
                    }
                }
            } finally {
                saving = false
                if (ok > 0) {
                    toast("Saved $ok file(s)")
                    uris = emptyList()
                }
                done()
            }
        }
    }
}

/** Shown at the top of the explorer while shared files are waiting for a folder. */
@Composable
fun IncomingBar(pane: PaneState) {
    val n = Incoming.uris.size
    if (n == 0) return
    val ctx = LocalContext.current
    val dir = pane.path
    Surface(color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                "$n shared file(s) waiting. Open the folder you want (this phone or a paired device), then press Save here.",
                fontSize = 13.sp,
            )
            Text(
                if (dir == null) "Choose a storage and a folder first" else pane.source.label + ": " + dir,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Incoming.lastError?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = { if (dir != null) Incoming.save(ctx, pane.source, dir) { pane.refresh() } },
                    enabled = dir != null && !Incoming.saving,
                ) { Text(if (Incoming.saving) "Saving..." else "Save here") }
                TextButton(onClick = { Incoming.uris = emptyList() }, enabled = !Incoming.saving) { Text("Cancel") }
            }
        }
    }
}
