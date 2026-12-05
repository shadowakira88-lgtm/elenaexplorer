package com.elena.explorer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
        s.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { Updater.check(true) }, enabled = !s.checking && !s.downloading) {
                Text("Check for updates")
            }
        }
    }
}
