package com.elena.explorer

import android.content.Context
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun restartSharing(ctx: Context) {
    if (!Prefs.sharing.value) return
    appScope.launch {
        Prefs.setSharing(false)
        delay(3000)
        Prefs.setSharing(true)
        ExplorerService.start(ctx)
    }
}

@Composable
fun SettingsScreen(onBack: () -> Unit) {
    var section by remember { mutableStateOf<String?>(null) }
    BackHandler { if (section != null) section = null else onBack() }
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(Prefs.deviceName) }
    var port by remember { mutableStateOf(Prefs.port.toString()) }
    var ddns by remember { mutableStateOf(Prefs.ddns) }
    var upnp by remember { mutableStateOf(Prefs.upnp) }
    var ro by remember { mutableStateOf(Prefs.readOnly) }
    var hideStd by remember { mutableStateOf(Prefs.hideEmptyStd) }
    var wanPub by remember { mutableStateOf(Prefs.wanPublish) }
    var wanPort by remember { mutableStateOf(if (Prefs.wanPort > 0) Prefs.wanPort.toString() else "") }
    val wanStatus by Wan.status.collectAsState()
    var auto by remember { mutableStateOf(Prefs.autoStart) }
    var keepDl by remember { mutableStateOf(Prefs.dlKeepAlive) }
    var confirmToken by remember { mutableStateOf(false) }
    val kmOn by KeyMap.enabled.collectAsState()
    val kmap by KeyMap.map.collectAsState()
    var assigning by remember { mutableStateOf<Act?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row { TextButton(onClick = { if (section != null) section = null else onBack() }) { Text(if (section != null) "< Settings" else "< Back") } }
        Text(section ?: "Settings", fontSize = 22.sp, fontWeight = FontWeight.Medium)
        when (section) {
            null -> {
                SettingsEntry("App update", "Version and check for updates") { section = "App update" }
                SettingsEntry("VR mode", "Goggles view, size, eye distance, position") { section = "VR mode" }
                SettingsEntry("Sharing", "Device name, port, UPnP, DDNS, read-only, auto start") { section = "Sharing" }
                SettingsEntry("Keypad", "Teach your keypad and map explorer keys") { section = "Keypad" }
                SettingsEntry("Background and access", "Battery, file permission, reset access key") { section = "Background and access" }
            }
            "App update" -> UpdateCard()
            "VR mode" -> VrSettingsCard()
            "Sharing" -> {
        OutlinedTextField(
            value = name,
            onValueChange = {
                name = it
                Prefs.deviceName = it
            },
            label = { Text("This phone's name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = port,
                onValueChange = { v -> port = v.filter { it.isDigit() }.take(5) },
                label = { Text("Port (1024-65535)") },
                singleLine = true,
                numeric = true,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = {
                val n = port.toIntOrNull()
                if (n == null || n !in 1024..65535) {
                    toast("Port must be between 1024 and 65535")
                } else {
                    Prefs.port = n
                    toast("Port saved")
                    restartSharing(ctx)
                }
            }) { Text("Apply") }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Automatic port forwarding (UPnP)", fontWeight = FontWeight.Medium)
                Text("Asks your router to open the port so the other phone can reach this one from the internet.", fontSize = 13.sp)
            }
            Switch(checked = upnp, onCheckedChange = {
                upnp = it
                Prefs.upnp = it
                ServerState.retryUpnp.set(true)
            })
        }

        OutlinedTextField(
            value = ddns,
            onValueChange = {
                ddns = it
                Prefs.ddns = it
            },
            label = { Text("DDNS hostname (optional)") },
            supportingText = { Text("e.g. myhome.duckdns.org - keeps working when your public IP changes") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Publish internet address", fontWeight = FontWeight.Medium)
                Text("Saves this device's internet IP and port in an online directory so your other devices find it without DDNS. The router must forward the port and your ISP must give a real public IP. The pairing token is never uploaded.", fontSize = 13.sp)
                Text(wanStatus, fontSize = 12.sp)
            }
            Switch(checked = wanPub, onCheckedChange = {
                wanPub = it
                Prefs.wanPublish = it
            })
        }
        if (wanPub) {
            OutlinedTextField(
                value = wanPort,
                onValueChange = { v ->
                    val d = v.filter { it.isDigit() }.take(5)
                    wanPort = d
                    Prefs.wanPort = d.toIntOrNull() ?: 0
                },
                label = { Text("Port opened on the router (optional)") },
                supportingText = { Text("Leave empty to use the same port as this app") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Read-only mode", fontWeight = FontWeight.Medium)
                Text("Other phones can browse and download but not change anything here.", fontSize = 13.sp)
            }
            Switch(checked = ro, onCheckedChange = {
                ro = it
                Prefs.readOnly = it
            })
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Hide empty standard folders", fontWeight = FontWeight.Medium)
                Text("Leaves Movies, Music, Pictures, DCIM, Download and similar folders out of the list when they are empty. Takes effect the next time a folder is opened or refreshed.", fontSize = 13.sp)
            }
            Switch(checked = hideStd, onCheckedChange = {
                hideStd = it
                Prefs.hideEmptyStd = it
            })
        }
        var hiddenList by remember { mutableStateOf(Prefs.hiddenFolders()) }
        Text("Hidden folders", fontWeight = FontWeight.Medium)
        Text("Folders hidden on this phone, also for the other paired devices and Shadow Kodi that browse it. Use \"Hide this folder\" in the file menu to add one.", fontSize = 13.sp)
        if (hiddenList.isEmpty()) Text("None", fontSize = 13.sp)
        for (h in hiddenList) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (h.startsWith("*/")) "Every folder named ${h.substring(2)}" else h, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    Prefs.setHiddenFolder(h, false)
                    hiddenList = Prefs.hiddenFolders()
                }) { Text("Show") }
            }
        }
        var shareList by remember { mutableStateOf(Prefs.shareHidden()) }
        Text("Hidden from paired devices", fontWeight = FontWeight.Medium)
        Text("Storages and folders of this phone that paired devices cannot see. This phone still shows them.", fontSize = 13.sp)
        if (shareList.isEmpty()) Text("None", fontSize = 13.sp)
        for (h in shareList) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(h, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    Prefs.setShareHidden(h, false)
                    shareList = Prefs.shareHidden()
                }) { Text("Show") }
            }
        }
        var viewList by remember { mutableStateOf(Prefs.viewHidden()) }
        Text("Hidden in my list", fontWeight = FontWeight.Medium)
        Text("Storages and folders left out of the lists on this phone only.", fontSize = 13.sp)
        if (viewList.isEmpty()) Text("None", fontSize = 13.sp)
        for (h in viewList) {
            val devId = h.substringBefore('|')
            val devName = if (devId == "local") "This phone" else (Prefs.peers.value.firstOrNull { it.id == devId }?.name ?: "Device")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("$devName: ${h.substringAfter('|')}", fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    Prefs.setViewHidden(devId, h.substringAfter('|'), false)
                    viewList = Prefs.viewHidden()
                }) { Text("Show") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Start sharing after reboot", fontWeight = FontWeight.Medium)
                Text("If sharing was ON when the phone restarted.", fontSize = 13.sp)
            }
            Switch(checked = auto, onCheckedChange = {
                auto = it
                Prefs.autoStart = it
            })
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Keep downloads running", fontWeight = FontWeight.Medium)
                Text("If Shadow Explorer is killed or the device restarts, unfinished downloads (for paired phones) start again by themselves and continue. Off = they continue only when you open the app.", fontSize = 13.sp)
            }
            Switch(checked = keepDl, onCheckedChange = {
                keepDl = it
                Prefs.dlKeepAlive = it
            })
        }
            }
            "Keypad" -> {
        NavKeysCard()

        Text("Keypad mapping", fontSize = 18.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Use keypad / gamepad keys", fontWeight = FontWeight.Medium)
                Text("Control the file explorer with D-pad, gamepad buttons or a keyboard. A highlighted cursor shows where you are.", fontSize = 13.sp)
            }
            Switch(checked = kmOn, onCheckedChange = { KeyMap.setEnabled(it) })
        }
        Act.values().forEach { act ->
            val keys = kmap.filterValues { it == act }.keys.map { KeyMap.name(it) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(act.label, fontSize = 15.sp)
                    Text(
                        if (keys.isEmpty()) "not set" else keys.joinToString(", "),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { assigning = act }) { Text("Add key") }
                TextButton(onClick = { KeyMap.clear(act) }) { Text("Clear") }
            }
        }
        OutlinedButton(onClick = { KeyMap.reset() }, modifier = Modifier.fillMaxWidth()) { Text("Reset to default keys") }
            }
            else -> {
        OutlinedButton(onClick = { Perm.requestBatteryExemption(ctx) }, modifier = Modifier.fillMaxWidth()) {
            Text("Keep running in background (battery)")
        }
        OutlinedButton(onClick = { Perm.requestAllFiles(ctx) }, modifier = Modifier.fillMaxWidth()) {
            Text("File access permission")
        }
        OutlinedButton(onClick = { confirmToken = true }, modifier = Modifier.fillMaxWidth()) {
            Text("Reset access key (unpair everyone)")
        }
        Text(
            "Tip: on Infinix / Xiaomi / Oppo also lock the app in Recents and allow Auto-start, otherwise the system may kill the sharing service.",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
            }
        }
    }

    assigning?.let { act ->
        DisposableEffect(act) {
            KeyBus.capture = { code ->
                if (code != KeyEvent.KEYCODE_BACK) {
                    KeyMap.bind(act, code)
                    toast("${KeyMap.name(code)} = ${act.label}")
                }
                assigning = null
            }
            onDispose { KeyBus.capture = null }
        }
        AlertDialog(
            onDismissRequest = { assigning = null },
            title = { Text(act.label) },
            text = { Text("Press the key or button you want to use. Press Back to cancel.") },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { assigning = null }) { Text("Cancel") } },
        )
    }

    if (confirmToken) {
        AlertDialog(
            onDismissRequest = { confirmToken = false },
            title = { Text("Reset access key?") },
            text = { Text("Every phone that was paired with this one will lose access until you show them a new code.") },
            confirmButton = {
                TextButton(onClick = {
                    Prefs.regenerateToken()
                    confirmToken = false
                    toast("New access key created")
                }) { Text("Reset") }
            },
            dismissButton = { TextButton(onClick = { confirmToken = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SettingsEntry(title: String, sub: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            Text(sub, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
