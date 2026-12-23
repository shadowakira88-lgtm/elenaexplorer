package com.elena.explorer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Files this phone is downloading because a paired phone (Shadow Browser) asked for it. */
@Composable
fun RemoteDownloadsCard(jobs: List<DlJob>) {
    SectionCard("Downloads for paired phones") {
        jobs.forEach { j ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(j.shownName, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                if (j.st == "running" || j.st == "waiting" || j.st == "paused") {
                    if (j.total > 0) LinearProgressIndicator(progress = { (j.done.toFloat() / j.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                val line = when (j.st) {
                    "queued" -> "Waiting to start"
                    "running" -> fmtSize(j.done) + (if (j.total > 0) " of ${fmtSize(j.total)}" else "") + (if (j.speed > 0) "  -  ${fmtSize(j.speed)}/s" else "")
                    "waiting" -> j.note ?: "Waiting"
                    "paused" -> "Paused at ${fmtSize(j.done)}" + (if (j.total > 0) " of ${fmtSize(j.total)}" else "")
                    "done" -> "Saved  -  ${fmtSize(j.total)}"
                    else -> j.err ?: "Failed"
                }
                Text(
                    (if (j.from.isNotBlank()) "From ${j.from}: " else "") + line,
                    fontSize = 12.sp,
                    color = if (j.st == "failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    when (j.st) {
                        "queued", "running", "waiting" -> TextButton(onClick = { RemoteDl.pause(j.id) }, Modifier.weight(1f)) { Text("Pause") }
                        "paused", "failed" -> TextButton(onClick = { RemoteDl.resume(j.id) }, Modifier.weight(1f)) { Text("Resume") }
                    }
                    // wide buttons across the card, so the keypad can step straight down through the list
                    TextButton(onClick = { RemoteDl.cancel(j.id) }, Modifier.weight(1f)) { Text(if (j.st == "done") "Remove from list" else "Cancel") }
                }
            }
        }
        if (jobs.any { it.st == "done" }) {
            TextButton(onClick = { RemoteDl.clearFinished() }, modifier = Modifier.fillMaxWidth()) { Text("Clear finished") }
        }
    }
}

/** What is downloading on a paired device (for example the Android box), with the same controls as on that device. */
@Composable
fun DownloadsScreen(peerId: String, onBack: () -> Unit) {
    BackHandler { onBack() }
    val src = remember(peerId) { RemoteSource(peerId) }
    val name = Prefs.peers.value.firstOrNull { it.id == peerId }?.name ?: "Device"
    var jobs by remember { mutableStateOf<List<DlJob>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<DlJob?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun load() {
        try {
            val l = withContext(Dispatchers.IO) { src.dlList() }
            jobs = l.sortedByDescending { it.created }
            error = null
        } catch (e: SourceException) {
            error = if (e.status == 404) "Update Shadow Explorer on $name first: it does not have a downloads list yet" else e.message
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        }
        loaded = true
    }

    LaunchedEffect(peerId) {
        while (true) {
            load()
            delay(2000)
        }
    }

    fun act(f: () -> Unit) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { f() }
            } catch (e: SourceException) {
                toast(e.message ?: "Failed")
            } catch (e: Exception) {
                toast(e.message ?: "Failed")
            }
            load()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("< Back") }
            androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            OutlinedButton(onClick = { scope.launch { load() } }) { Text("Refresh") }
        }
        Text("Downloads on $name", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text("Updates by itself every 2 seconds.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 14.sp) }
        if (loaded && error == null && jobs.isEmpty()) Text("Nothing is downloading on $name.", fontSize = 14.sp)
        if (jobs.any { it.st == "done" }) {
            OutlinedButton(onClick = { act { src.dlClear() } }, modifier = Modifier.fillMaxWidth()) { Text("Clear finished") }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(jobs, key = { it.id }) { j ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(j.shownName, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
                    if (j.st == "running" || j.st == "waiting" || j.st == "paused") {
                        if (j.total > 0) LinearProgressIndicator(progress = { (j.done.toFloat() / j.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    val pct = if (j.total > 0) " (${(j.done * 100 / j.total).coerceIn(0, 100)}%)" else ""
                    val line = when (j.st) {
                        "queued" -> "Waiting to start"
                        "running" -> fmtSize(j.done) + (if (j.total > 0) " of ${fmtSize(j.total)}" else "") + pct + (if (j.speed > 0) "  -  ${fmtSize(j.speed)}/s" else "")
                        "waiting" -> j.note ?: "Waiting"
                        "paused" -> "Paused at ${fmtSize(j.done)}" + (if (j.total > 0) " of ${fmtSize(j.total)}" else "")
                        "done" -> "Saved  -  ${fmtSize(j.total)}"
                        else -> j.err ?: "Failed"
                    }
                    Text(
                        (if (j.from.isNotBlank()) "From ${j.from}: " else "") + line,
                        fontSize = 12.sp,
                        color = if (j.st == "failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (j.st == "done" && j.path != null) {
                        Text(j.path, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        when (j.st) {
                            "queued", "running", "waiting" -> TextButton(onClick = { act { src.dlPause(j.id) } }, Modifier.weight(1f)) { Text("Pause") }
                            "paused", "failed" -> TextButton(onClick = { act { src.dlResume(j.id) } }, Modifier.weight(1f)) { Text("Resume") }
                        }
                        TextButton(
                            onClick = { if (j.st == "done") act { src.dlCancel(j.id) } else confirm = j },
                            Modifier.weight(1f),
                        ) { Text(if (j.st == "done") "Remove from list" else "Stop and delete") }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    confirm?.let { j ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Stop and delete?") },
            text = { Text("${j.shownName} stops downloading on $name and the part that was already downloaded is deleted there.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    act { src.dlCancel(j.id) }
                }) { Text("Stop and delete") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Keep") } },
        )
    }
}
