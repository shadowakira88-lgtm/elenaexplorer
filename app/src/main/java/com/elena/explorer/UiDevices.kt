package com.elena.explorer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext

/** "Switch device": this phone plus every paired device that answers right now. */
@Composable
fun DevicePicker(pane: PaneState, onClose: () -> Unit) {
    val peers by Prefs.peers.collectAsState()
    var online by remember { mutableStateOf<Map<String, Boolean>?>(null) }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(peers, tick) {
        online = null
        online = withContext(Dispatchers.IO) {
            peers.map { p ->
                async {
                    val ok = try {
                        Net.resolveBase(p, true)
                        true
                    } catch (e: Exception) {
                        false
                    }
                    Pair(p.id, ok)
                }
            }.awaitAll().toMap()
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Switch device") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                FocusRow(onClick = {
                    pane.switchTo(LocalSource)
                    onClose()
                }) {
                    Text("This phone", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    if (pane.source.id == "local") Text("current", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
                val res = online
                when {
                    peers.isEmpty() -> {
                        Spacer(Modifier.height(8.dp))
                        Text("No paired devices yet. Add one from the Home screen (Add device).", fontSize = 13.sp)
                    }
                    res == null -> {
                        Spacer(Modifier.height(8.dp))
                        Text("Looking for online devices...", fontSize = 13.sp)
                    }
                    else -> {
                        val up = peers.filter { res[it.id] == true }
                        up.forEach { p ->
                            FocusRow(onClick = {
                                pane.switchTo(RemoteSource(p.id))
                                onClose()
                            }) {
                                Text(p.name, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                Spacer(Modifier.width(8.dp))
                                if (pane.source.id == p.id) Text("current", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        if (up.isEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text("No paired device is online right now.", fontSize = 13.sp)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        dismissButton = { TextButton(onClick = { tick++ }) { Text("Refresh") } },
    )
}
