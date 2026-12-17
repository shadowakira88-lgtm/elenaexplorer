package com.elena.explorer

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
