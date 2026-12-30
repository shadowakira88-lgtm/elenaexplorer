package com.elena.explorer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private fun apkLabel(v: String) = when (v) { "box" -> "Android box"; "tv" -> "Old TV"; else -> "Phone" }

@Composable
fun UpdateCard() {
    val ctx = LocalContext.current
    val s by Updater.state.collectAsState()
    LaunchedEffect(Unit) { Updater.check() }
    SectionCard("App update") {
        Text("Installed: ${BuildConfig.VERSION_NAME}", fontSize = 13.sp)
        val info = s.info
        when {
            s.downloading -> {
                Text("Downloading update...", fontSize = 14.sp)
                LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
            }
            info != null -> {
                Text("New version ${info.name} is available", fontSize = 14.sp)
                Button(onClick = { Updater.downloadAndInstall(ctx) }) { Text("Update now") }
            }
            s.checking -> Text("Checking for updates...", fontSize = 14.sp)
            s.upToDate -> Text("You have the latest version", fontSize = 14.sp)
        }
        val v by Updater.variant.collectAsState()
        Text("Version to install", fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((k, label) in listOf("phone" to "Phone", "box" to "Android box", "tv" to "Old TV")) {
                if (v == k) Button(onClick = {}) { Text(label) }
                else OutlinedButton(onClick = { Updater.setVariant(k) }) { Text(label) }
            }
        }
        Text(
            when (v) {
                "box" -> "Android 11 or newer boxes and TVs: all files access, TV defaults"
                "tv" -> "Android 10 and older TVs"
                else -> "Phones and tablets"
            },
            fontSize = 12.sp,
        )
        if (info == null && s.latest != null && !s.downloading) {
            OutlinedButton(onClick = { Updater.downloadAndInstall(ctx) }) {
                Text("Install ${s.latest!!.name} as ${apkLabel(v)}")
            }
        }
        s.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { Updater.check(true) }, enabled = !s.checking && !s.downloading) {
                Text("Check for updates")
            }
        }
    }
}
