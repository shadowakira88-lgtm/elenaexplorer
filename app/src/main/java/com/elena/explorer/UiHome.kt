package com.elena.explorer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.border
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

@Composable
fun SectionCard(title: String, collapsible: Boolean = false, icon: Int? = null, status: String? = null, content: @Composable () -> Unit) {
    // a collapsible card starts closed; tapping the title row opens or closes it
    var open by rememberSaveable(title) { mutableStateOf(!collapsible) }
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, shape)
            .border(0.5.dp, MaterialTheme.colorScheme.outline, shape)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val head: @Composable (Modifier) -> Unit = { m ->
            Row(m.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    PhIcon(icon, size = 20.dp)
                    Spacer(Modifier.width(10.dp))
                }
                Text(title, fontWeight = FontWeight.Medium, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                if (status != null) {
                    Text(status, fontSize = 12.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                }
                if (collapsible) PhIcon(R.drawable.ph_caret_down, Modifier.rotate(if (open) 180f else 0f), size = 18.dp)
            }
        }
        if (collapsible) {
            head(Modifier.kpNav({ open = !open }, shape = RoundedCornerShape(8.dp)).clickable { open = !open })
        } else head(Modifier)
        if (open) Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

/** Duotone icon + label for the buttons of a paired device (icon above the label, or beside it for a wide button). */
@Composable
private fun IconLabel(icon: Int, label: String, enabled: Boolean, row: Boolean = false) {
    val tint = if (enabled) PhBlue else PhBlue.copy(alpha = 0.4f)
    if (row) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PhIcon(icon, tint = tint)
            Spacer(Modifier.width(8.dp))
            Text(label)
        }
    } else {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            PhIcon(icon, tint = tint)
            Text(label)
        }
    }
}

/** One button of a paired device: duotone icon above a one-line label, no background. */
@Composable
private fun RowScope.DevBtn(icon: Int, label: String, tint: Color, labelColor: Color, enabled: Boolean, onClick: () -> Unit) {
    val sh = RoundedCornerShape(12.dp)
    val a = if (enabled) 1f else 0.4f
    Column(
        Modifier
            .weight(1f)
            .kpNav(onClick, shape = sh)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PhIcon(icon, tint = tint.copy(alpha = tint.alpha * a))
        Text(label, color = labelColor.copy(alpha = labelColor.alpha * a), fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
    }
}

@Composable
fun HomeScreen(go: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val sharing by Prefs.sharing.collectAsState()
    val running by ServerState.running.collectAsState()
    val lan by ServerState.lanAddrs.collectAsState()
    val upnp by ServerState.upnp.collectAsState()
    val upnpOk by ServerState.upnpOk.collectAsState()
    val ext by ServerState.routerExtIp.collectAsState()
    val web by ServerState.webIp.collectAsState()
    val cgnat by ServerState.cgnat.collectAsState()
    val clients by ServerState.clients.collectAsState()
    val err by ServerState.error.collectAsState()
    val peers by Prefs.peers.collectAsState()
    val vr by Prefs.vr.collectAsState()
    val tick by UiBus.resume.collectAsState()
    val hasAll = remember(tick) { Perm.hasAllFiles() }
    var showHelp by remember { mutableStateOf(false) }
    var keypadWizard by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<Peer?>(null) }
    var openId by remember { mutableStateOf<String?>(null) }
    var pairFrom by remember { mutableStateOf<Peer?>(null) }
    var online by remember { mutableStateOf<Map<String, String?>>(emptyMap()) }
    var pingTick by remember { mutableStateOf(0) }
    val port = Prefs.port

    // There is no global switch any more: this phone is always ready, each paired device has its own Share button.
    LaunchedEffect(sharing) {
        if (!sharing) {
            Prefs.setSharing(true)
            ExplorerService.start(ctx)
        }
    }

    LaunchedEffect(peers, tick, pingTick) {
        val res = withContext(Dispatchers.IO) {
            peers.map { p ->
                async {
                    val r: String? = try {
                        Net.resolveBase(p, true)
                    } catch (e: Exception) {
                        null
                    }
                    Pair(p.id, r)
                }
            }.awaitAll().toMap()
        }
        online = res
        // devices paired before this version (or never told): make them list this phone too, once
        withContext(Dispatchers.IO) {
            for (p in peers) {
                if (res[p.id] != null && !Prefs.isIntroduced(p.id) && Net.introduce(p)) Prefs.markIntroduced(p.id)
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Shadow Explorer", fontSize = 26.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onBackground)

        SectionCard("Paired devices", icon = R.drawable.ph_television) {
            if (peers.isEmpty()) {
                Text(
                    "No device yet. Open \"My pairing code\" on the other phone, then tap Add device here and scan it.",
                    fontSize = 14.sp,
                )
            }
            peers.forEach { p ->
                val addr = online[p.id]
                val isOpen = openId == p.id
                val card = RoundedCornerShape(14.dp)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(Color.Transparent, card),
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .kpNav({ openId = if (isOpen) null else p.id }, shape = card)
                            .clickable { openId = if (isOpen) null else p.id }
                            .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(10.dp)
                                .background(if (addr != null) PhGreen else Color(0xFF5C5C58), CircleShape),
                        )
                        Spacer(Modifier.width(10.dp))
                        PhIcon(deviceIconRes(p.name), tint = if (addr != null) MaterialTheme.colorScheme.onSurface else PhBlue.copy(alpha = 0.6f))
                        Spacer(Modifier.width(10.dp))
                        Text(p.name, fontWeight = FontWeight.Medium, fontSize = 16.sp, modifier = Modifier.weight(1f).padding(vertical = 8.dp), maxLines = 1)
                        val bat = if (addr != null) Net.battery[p.id] else null
                        if (bat != null) {
                            Text(
                                "${bat.first}%" + if (bat.second) " +" else "",
                                fontSize = 13.sp,
                                color = if (bat.second) PhGreen else if (bat.first <= 20) Color(0xFFFF8A80) else Color(0xFF9A9A95),
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                        }
                        if (isOpen) {
                            val del = RoundedCornerShape(10.dp)
                            Box(
                                Modifier
                                    .size(44.dp)
                                    .kpNav({ removing = p }, shape = del)
                                    .clickable { removing = p },
                                contentAlignment = Alignment.Center,
                            ) { PhIcon(R.drawable.ph_trash) }
                        }
                    }
                    if (isOpen) {
                        Text(
                            addr ?: "not reachable right now",
                            fontSize = 12.sp,
                            modifier = Modifier.padding(start = 56.dp),
                        )
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { go(Screen.Downloads(p.id)) }, Modifier.weight(1f), enabled = addr != null) { IconLabel(R.drawable.ph_download_simple, "Downloads", addr != null, row = true) }
                            TextButton(onClick = { go(Screen.Rc(p.id)) }, Modifier.weight(1f), enabled = addr != null) { IconLabel(R.drawable.ph_monitor_play, "Remote", addr != null, row = true) }
                        }
                        if (peers.size > 1) TextButton(onClick = { pairFrom = p }, Modifier.padding(horizontal = 8.dp), enabled = addr != null) {
                            IconLabel(R.drawable.ph_plus_circle, "Pair with another device", addr != null, row = true)
                        }
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            DevBtn(R.drawable.ph_folder_open, "Browse", PhBlue, Color(0xFFC9C9C5), true) {
                                // the paired device goes in the top pane, one pane by default (the phone waits in the bottom pane for "2 panes")
                                if (Panes.b.source.id != "local") Panes.b.switchTo(LocalSource)
                                Panes.a.switchTo(RemoteSource(p.id))
                                Panes.dual = false
                                go(Screen.Explorer)
                            }
                            DevBtn(R.drawable.ph_images, "Gallery", PhBlue, Color(0xFFC9C9C5), addr != null) { go(Screen.Gallery(p.id)) }
                            DevBtn(R.drawable.ph_squares_four, "Apps", PhBlue, Color(0xFFC9C9C5), addr != null) { go(Screen.Apps(p.id)) }
                            // Share: ON = the icon lights up green, OFF = the icon is dim (this device may / may not open the files on this phone)
                            DevBtn(
                                R.drawable.ph_share_network,
                                if (p.share) "Share ON" else "Share OFF",
                                if (p.share) PhGreen else PhBlue.copy(alpha = 0.35f),
                                if (p.share) PhGreen else Color(0xFF6A6A66),
                                true,
                            ) { Prefs.setPeerShare(p.id, !p.share) }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { go(Screen.AddDevice) }) {
                    PhIcon(R.drawable.ph_plus_circle, tint = MaterialTheme.colorScheme.onPrimary)
                    Spacer(Modifier.width(8.dp))
                    Text("Add device")
                }
                OutlinedButton(onClick = { pingTick++ }) {
                    PhIcon(R.drawable.ph_arrows_clockwise)
                    Spacer(Modifier.width(8.dp))
                    Text("Refresh")
                }
            }
        }

        pairFrom?.let { from ->
            AlertDialog(
                onDismissRequest = { pairFrom = null },
                title = { Text("Pair ${from.name} with") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Both devices will list each other. Each one can then open the other's files. Both must be online.", fontSize = 13.sp)
                        peers.filter { it.id != from.id }.forEach { other ->
                            TextButton(onClick = {
                                pairFrom = null
                                toast("Pairing ${from.name} with ${other.name}...")
                                appScope.launch {
                                    val err = withContext(Dispatchers.IO) { Net.pairBetween(from, other) }
                                    toast(err ?: "${from.name} and ${other.name} now list each other")
                                }
                            }, Modifier.fillMaxWidth()) { Text(other.name, modifier = Modifier.fillMaxWidth()) }
                        }
                    }
                },
                confirmButton = {},
                dismissButton = { TextButton(onClick = { pairFrom = null }) { Text("Cancel") } },
            )
        }

        val dls by RemoteDl.jobs.collectAsState()
        if (dls.isNotEmpty()) RemoteDownloadsCard(dls)

        // Files, Gallery, Sync, Settings: one quiet row with labels
        Row(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp))
                .border(0.5.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                .padding(vertical = 4.dp, horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            DevBtn(R.drawable.ph_folder_open, "Files", MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.onSurface, true) {
                Panes.dual = false
                if (Panes.a.source.id != "local") Panes.a.switchTo(LocalSource)
                go(Screen.Explorer)
            }
            DevBtn(R.drawable.ph_images, "Gallery", PhBlue, Color(0xFFC9C9C5), true) { go(Screen.Gallery("local")) }
            DevBtn(R.drawable.ph_arrows_clockwise, "Sync", PhBlue, Color(0xFFC9C9C5), true) { go(Screen.Sync) }
            DevBtn(R.drawable.ph_gear, "Settings", PhBlue, Color(0xFFC9C9C5), true) { go(Screen.Settings) }
        }
        val logCtx = androidx.compose.ui.platform.LocalContext.current
        OutlinedButton(onClick = { AppLog.share(logCtx) }, Modifier.fillMaxWidth()) { Text("Share log to Elena") }

        SectionCard("VR mode", collapsible = true, icon = R.drawable.ph_game_controller, status = if (vr.on) "on" else "off") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (vr.on) "VR mode is ON" else "VR mode is OFF", fontWeight = FontWeight.Medium)
                    Text(
                        "ON: the screen turns horizontal and the app is shown twice side by side (left mirrors right) for VR goggles. Fine-tune it in Settings.",
                        fontSize = 13.sp,
                    )
                }
                Switch(checked = vr.on, onCheckedChange = { Prefs.setVr(vr.copy(on = it)) })
            }
        }

        val rcActive by Rc.active.collectAsState()
        val rcInput by Rc.inputOn.collectAsState()
        val rcAsk by Rc.pending.collectAsState()
        val rcLive by Rc.live.collectAsState()
        var rcAuto by remember { mutableStateOf(Prefs.rcAuto) }
        var rcHelp by remember { mutableStateOf(false) }
        SectionCard("Remote control", collapsible = true, icon = R.drawable.ph_monitor_play, status = if (rcInput) "touch on" else "view only") {
            Text(
                "Lets your paired devices see this screen" + (if (rcInput) " and tap, swipe and type on it" else "") +
                    ". You must allow it each time (Android asks you), and the paired device needs Share ON for it here.",
                fontSize = 13.sp,
            )
            Text(if (rcActive) "Screen is being shared right now" else if (rcLive) "Ready: waiting in standby for a paired device" else "Not shared", fontWeight = FontWeight.Medium, fontSize = 14.sp)
            Text(if (rcInput) "Touch control: ON" else "Touch control: OFF (view only)", fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (rcLive || rcActive) OutlinedButton(onClick = { Rc.stop() }) { Text("Stop sharing") }
                else Button(onClick = { MainActivity.inst?.askRc() }) { Text("Allow now") }
                if (!rcInput) OutlinedButton(onClick = {
                    if (Rc.enableInputByItself(ctx)) {
                        toast("Touch control switched on")
                    } else {
                        rcHelp = true
                    }
                }) { Text("Turn on touch control") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Auto-accept from paired devices", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text(
                        "Paired devices with Share ON open remote control without asking. Android still needs one Allow after this app starts; after that it stays ready until you press Stop sharing.",
                        fontSize = 12.sp,
                    )
                }
                Switch(checked = rcAuto, onCheckedChange = { rcAuto = it; Prefs.rcAuto = it })
            }
            if (!rcInput) Text("Touch control: in Accessibility settings, open Shadow Explorer and switch it on.", fontSize = 12.sp)
        }
        var keepOn by remember { mutableStateOf(Prefs.keepAlive) }
        SectionCard("Background", collapsible = true, icon = R.drawable.ph_arrows_clockwise) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Always keep Shadow Explorer running", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text(
                        "A helper checks every 5 seconds and starts Shadow Explorer again if it has stopped. For the best result run the adb lines from Elena once on this device.",
                        fontSize = 12.sp,
                    )
                }
                Switch(checked = keepOn, onCheckedChange = { keepOn = it; Prefs.keepAlive = it; KeepAlive.sync(ctx) })
            }
            var saveOn by remember { mutableStateOf(Prefs.bgOnlyDl) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Battery saver: background only for downloads", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text(
                        "When the app is closed or in the background it switches everything off (sharing server, router and internet address updates, folder sync, the keep-running helper) and only stays alive while a download or transfer is running. It starts again when you open the app. Overrides the switch above.",
                        fontSize = 12.sp,
                    )
                }
                Switch(checked = saveOn, onCheckedChange = {
                    saveOn = it
                    Prefs.bgOnlyDl = it
                    KeepAlive.sync(ctx)
                    try { ExplorerService.start(ctx) } catch (e: Exception) { }
                })
            }
        }
        if (rcHelp) {
            val adb = "adb shell pm grant com.elena.explorer android.permission.WRITE_SECURE_SETTINGS"
            AlertDialog(
                onDismissRequest = { rcHelp = false },
                title = { Text("Turn on touch control") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("1. Open Accessibility settings (button below). On a TV box it is often under Settings > Device Preferences > Accessibility, or Settings > System > Accessibility.", fontSize = 13.sp)
                        Text("2. Choose Shadow Explorer and switch it on.", fontSize = 13.sp)
                        Text("3. If it is greyed out (Android 12+): open App info for Shadow Explorer, tap the 3 dots, then 'Allow restricted settings', and try again.", fontSize = 13.sp)
                        Text("No Accessibility menu on this box? On a PC with adb, run this once, then press 'Turn on touch control' again:", fontSize = 13.sp)
                        Text(adb, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val tries = listOf(
                            android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS),
                            android.content.Intent().setClassName("com.android.tv.settings", "com.android.tv.settings.accessibility.AccessibilityActivity"),
                            android.content.Intent().setClassName("com.android.settings", "com.android.settings.accessibility.AccessibilitySettings"),
                            android.content.Intent("android.settings.ACCESSIBILITY_SETTINGS_FOR_SUW"),
                            android.content.Intent(android.provider.Settings.ACTION_SETTINGS),
                        )
                        var ok = false
                        for (i in tries) {
                            if (ok) break
                            try { ctx.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); ok = true } catch (e: Exception) { }
                        }
                        if (!ok) toast("This box has no Settings screen I can open. Use the adb command.")
                    }) { Text("Open settings") }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = {
                            try {
                                ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                            } catch (e: Exception) { toast("Cannot open App info") }
                        }) { Text("App info") }
                        TextButton(onClick = { rcHelp = false }) { Text("Close") }
                    }
                },
            )
        }
        rcAsk?.let { who ->
            AlertDialog(
                onDismissRequest = { Rc.pending.value = null },
                title = { Text("$who wants to see this screen") },
                text = { Text("Allow it to see" + (if (rcInput) " and control" else "") + " this device now?") },
                confirmButton = { TextButton(onClick = { Rc.pending.value = null; MainActivity.inst?.askRc() }) { Text("Allow") } },
                dismissButton = { TextButton(onClick = { Rc.pending.value = null }) { Text("Deny") } },
            )
        }

        SectionCard("Keypad", collapsible = true, icon = R.drawable.ph_keyboard) {
            Text(
                "Teach the app your keypad: press the keys you want for Up, Down, Left, Right, OK, Back and Menu. " +
                    "After that the whole app (Home, Settings, dialogs, keyboard, explorer) works with those keys.",
                fontSize = 13.sp,
            )
            Button(onClick = { keypadWizard = true }) { Text("Set up my keypad") }
        }

        if (!hasAll) {
            SectionCard("Permission needed") {
                Text("Allow \"All files access\" so Shadow Explorer can see and manage the files on this phone.")
                Button(onClick = { Perm.requestAllFiles(ctx) }) { Text("Allow file access") }
                TextButton(onClick = { Perm.adbHelp.value = true }) { Text("No screen for it? Allow with ADB") }
            }
        }

        SectionCard("Share this phone", collapsible = true, icon = R.drawable.ph_share_network) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(Prefs.deviceName, fontWeight = FontWeight.Medium)
                    Text(
                        if (running) "Ready - use the Share button on each paired device to allow or block it"
                        else "Starting...",
                        fontSize = 13.sp,
                    )
                }
            }
            err?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
            var introOn by remember { mutableStateOf(Prefs.allowIntro) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Let paired devices add other devices here", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text("A paired device can tell this phone about another paired device, so they list each other.", fontSize = 12.sp)
                }
                Switch(checked = introOn, onCheckedChange = { introOn = it; Prefs.allowIntro = it })
            }
            if (running) {
                Text("Same Wi-Fi:", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                if (lan.isEmpty()) Text("No Wi-Fi address yet", fontSize = 13.sp)
                lan.forEach { Text("$it:$port", fontSize = 14.sp) }
                Text("From the internet:", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                val pub = web ?: ext
                Text(if (pub != null) "$pub:$port" else "(public address not known yet)", fontSize = 14.sp)
                Text(
                    upnp,
                    fontSize = 13.sp,
                    color = if (upnpOk) PhGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (cgnat) {
                    Text(
                        "Your internet provider seems to share one public address between many customers (CGNAT). " +
                            "Port forwarding cannot work from outside. Ask the provider for a public IP.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (clients > 0) Text("$clients connection(s) right now", fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { ServerState.retryUpnp.set(true); toast("Retrying...") }) { Text("Retry forwarding") }
                    TextButton(onClick = { showHelp = true }) { Text("Manual help") }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { go(Screen.MyCode) }) { Text("My pairing code") }
            }
        }

    }

    removing?.let { p ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${p.name}?") },
            text = { Text("You will need to scan its code again to reconnect.") },
            confirmButton = {
                TextButton(onClick = {
                    Prefs.removePeer(p.id)
                    removing = null
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }

    if (keypadWizard) NavWizard { keypadWizard = false }

    if (showHelp) {
        AlertDialog(
            onDismissRequest = { showHelp = false },
            title = { Text("Manual port forwarding") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "If automatic forwarding fails, do this once in your router:\n\n" +
                            "1. Open the router page (often 192.168.1.1 or 192.168.0.1) and log in.\n" +
                            "2. Find Port Forwarding / Virtual Server / NAT.\n" +
                            "3. Add a rule: protocol TCP, external port $port, internal IP ${lan.firstOrNull() ?: "(this phone's Wi-Fi IP)"}, internal port $port.\n" +
                            "4. Save, then on the other phone (on mobile data) pair using this phone's public address ${web ?: ext ?: "(see whatismyip)"}:$port.\n\n" +
                            "Tips:\n" +
                            "- Give this phone a fixed IP in the router (DHCP reservation) so the rule keeps working.\n" +
                            "- If your public IP changes, set a DDNS hostname in Settings.\n" +
                            "- If the router's WAN IP is different from the public IP shown above, your provider uses CGNAT and no router setting can fix it.",
                        fontSize = 14.sp,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { showHelp = false }) { Text("OK") } },
        )
    }
}
