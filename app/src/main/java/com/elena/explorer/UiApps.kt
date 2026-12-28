package com.elena.explorer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** An app installed on the other device. */
data class DevApp(val name: String, val pkg: String, val version: String, val system: Boolean)

/** One Elena app, as seen on the other device. */
data class AppRow(
    val app: CatApp,
    val installed: String? = null,
    val latest: String? = null,
    val checking: Boolean = true,
    val error: String? = null,
    val busy: Boolean = false,
    val progress: Float = 0f,
    val note: String? = null,
) {
    val hasUpdate: Boolean get() = installed != null && latest != null && AppVer.isNewer(latest, installed)
}

/** Everything the Apps screen of one paired device shows, and the actions on it. */
class AppsModel(private val peerId: String) {
    private val src = RemoteSource(peerId)
    val deviceName: String get() = Prefs.peers.value.firstOrNull { it.id == peerId }?.name ?: "Device"

    val windows = MutableStateFlow(false)
    val loading = MutableStateFlow(true)
    val error = MutableStateFlow<String?>(null)
    val canInstall = MutableStateFlow(true)
    val installedApps = MutableStateFlow<List<DevApp>>(emptyList())
    val rows = MutableStateFlow<List<AppRow>>(emptyList())
    val message = MutableStateFlow<String?>(null)

    private fun patch(pkg: String, f: (AppRow) -> AppRow) {
        rows.update { l -> l.map { if (it.app.pkg == pkg) f(it) else it } }
    }

    private fun matchWindows(app: CatApp, list: List<DevApp>): String? {
        val m = app.win?.match ?: return null
        return list.firstOrNull { it.name.contains(m, ignoreCase = true) }?.version?.ifBlank { "?" }
    }

    fun refresh() {
        if (rows.value.any { it.busy }) return
        loading.value = true
        error.value = null
        appScope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    val info = src.infoJson()
                    val win = info.optString("platform", "android") == "windows"
                    val j = try {
                        src.apps()
                    } catch (e: SourceException) {
                        if (e.status == 404) {
                            throw SourceException("Update Shadow Explorer on ${deviceName} first: it does not know the apps list yet", 404)
                        }
                        throw e
                    }
                    val a = j.optJSONArray("apps")
                    val list = ArrayList<DevApp>()
                    if (a != null) {
                        for (i in 0 until a.length()) {
                            val o = a.getJSONObject(i)
                            list += DevApp(o.optString("n"), o.optString("p"), o.optString("v"), o.optBoolean("s"))
                        }
                    }
                    list.sortBy { it.name.lowercase() }
                    Triple(win, list, j.optBoolean("canInstall", true))
                }
                val (win, list, can) = data
                windows.value = win
                canInstall.value = can
                installedApps.value = list
                val cat = withContext(Dispatchers.IO) { AppCatalog.load() }
                val entries = if (win) cat.filter { it.win != null } else listOf(AppCatalog.installer) + cat
                rows.value = entries.map { app ->
                    val inst = if (win) matchWindows(app, list) else list.firstOrNull { it.pkg == app.pkg }?.version?.ifBlank { "?" }
                    AppRow(app, installed = inst)
                }
                loading.value = false
                withContext(Dispatchers.IO) {
                    entries.map { app ->
                        async {
                            val r = runCatching { AppCatalog.latestTag(app, win) }
                            patch(app.pkg) {
                                it.copy(latest = r.getOrNull(), error = r.exceptionOrNull()?.message, checking = false)
                            }
                        }
                    }.awaitAll()
                }
            } catch (e: Exception) {
                error.value = e.message ?: "Could not read the apps of $deviceName"
            } finally {
                loading.value = false
            }
        }
    }

    fun openOnDevice(pkg: String) {
        appScope.launch {
            try {
                withContext(Dispatchers.IO) { src.launch(pkg) }
                message.value = "Asked $deviceName to open it. If nothing opens, tap the notification on that device."
            } catch (e: Exception) {
                message.value = e.message ?: "Could not open it"
            }
        }
    }

    /** The main button of a row: Install, Update, or (when current) open on the device. */
    fun act(pkg: String) {
        val r = rows.value.firstOrNull { it.app.pkg == pkg } ?: return
        if (r.busy) return
        val win = windows.value
        if (r.installed != null && !r.hasUpdate) {
            if (!win) openOnDevice(pkg)
            return
        }
        val tag = r.latest
        if (tag == null) {
            message.value = "${r.app.name}: ${r.error ?: "no version found yet, tap Refresh"}"
            return
        }
        if (rows.value.any { it.busy }) {
            message.value = "Wait for the current install to finish"
            return
        }
        val asset = if (win) r.app.win?.asset ?: return else r.app.asset
        patch(pkg) { it.copy(busy = true, progress = 0f, note = "Downloading...") }
        appScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val f = File(App.instance.cacheDir, "push/$asset")
                    AppCatalog.download(AppCatalog.assetUrl(r.app.repo, tag, asset), f) { p ->
                        patch(pkg) { it.copy(progress = p) }
                    }
                    patch(pkg) { it.copy(note = "Sending to $deviceName...", progress = 0f) }
                    val params = if (win) listOf("name" to asset, "app" to pkg) else listOf("pkg" to pkg)
                    try {
                        src.pushInstall(f, params) { p -> patch(pkg) { it.copy(progress = p) } }
                    } finally {
                        f.delete()
                    }
                }
                if (win) {
                    message.value = "${r.app.name}: started on $deviceName"
                    patch(pkg) { it.copy(busy = false, note = null) }
                    delay(4000)
                    refresh()
                } else {
                    waitForInstall(pkg, r.app.name)
                }
            } catch (e: Exception) {
                patch(pkg) { it.copy(busy = false, note = null) }
                AppLog.add("apps", "update ${r.app.name} ($tag) on $deviceName failed", e)
                message.value = "${r.app.name}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private suspend fun waitForInstall(pkg: String, name: String) {
        var tries = 0
        while (tries < 90) {
            delay(2000)
            tries++
            val st = try {
                withContext(Dispatchers.IO) { src.installStatus(pkg) }
            } catch (e: Exception) {
                continue
            }
            when (st.optString("state")) {
                "confirm" -> patch(pkg) { it.copy(progress = 0f, note = "Waiting: tap Install on $deviceName (screen or notification)") }
                "installing" -> patch(pkg) { it.copy(progress = 0f, note = "Installing on $deviceName...") }
                "success" -> {
                    patch(pkg) { it.copy(busy = false, note = null) }
                    message.value = "$name installed on $deviceName"
                    refresh()
                    return
                }
                "failed" -> {
                    patch(pkg) { it.copy(busy = false, note = null) }
                    message.value = "$name: ${st.optString("msg").ifBlank { "install failed" }}"
                    return
                }
            }
        }
        patch(pkg) { it.copy(busy = false, note = null) }
        message.value = "$name: no answer from $deviceName yet. Check that device, then tap Refresh."
        refresh()
    }
}

@Composable
fun AppsScreen(peerId: String, onBack: () -> Unit) {
    BackHandler { onBack() }
    val model = remember(peerId) { AppsModel(peerId) }
    LaunchedEffect(model) { model.refresh() }
    val win by model.windows.collectAsState()
    val loading by model.loading.collectAsState()
    val error by model.error.collectAsState()
    val msg by model.message.collectAsState()
    val canInstall by model.canInstall.collectAsState()
    var tab by remember { mutableStateOf(0) }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("< Back") }
            Spacer(Modifier.weight(1f))
            OutlinedButton(onClick = { model.refresh() }, enabled = !loading) { Text(if (loading) "Loading..." else "Refresh") }
        }
        Text("Apps on ${model.deviceName}", fontSize = 22.sp, fontWeight = FontWeight.Medium)
        Text(
            if (win) "Windows PC. Only Elena apps that have a Windows build can be installed here, and the PC asks for your OK first."
            else "Android device. You can install and update Elena apps on it from here.",
            fontSize = 13.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (tab == 0) Button(onClick = { tab = 0 }) { Text("Elena apps") } else OutlinedButton(onClick = { tab = 0 }) { Text("Elena apps") }
            if (tab == 1) Button(onClick = { tab = 1 }) { Text("Installed apps") } else OutlinedButton(onClick = { tab = 1 }) { Text("Installed apps") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 14.sp) }
        msg?.let {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(it, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { model.message.value = null }) { Text("OK") }
            }
        }
        if (!win && !canInstall && tab == 0) {
            Text(
                "That device has not allowed \"Install unknown apps\" for Shadow Explorer yet. Its settings page opens there on the first install.",
                fontSize = 12.sp,
                color = Color(0xFFFFB74D),
            )
        }
        if (tab == 0) ElenaAppsTab(model, win) else InstalledTab(model, win)
    }
}

@Composable
private fun ElenaAppsTab(model: AppsModel, win: Boolean) {
    val rows by model.rows.collectAsState()
    val loading by model.loading.collectAsState()
    if (rows.isEmpty() && !loading) {
        Text(if (win) "No Elena app has a Windows build yet." else "Nothing to show.", fontSize = 14.sp)
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(rows, key = { it.app.pkg }) { r -> ElenaAppRow(model, r, win) }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun ElenaAppRow(model: AppsModel, r: AppRow, win: Boolean) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(r.app.name, fontWeight = FontWeight.Medium, fontSize = 16.sp)
        if (r.app.desc.isNotBlank()) Text(r.app.desc, fontSize = 12.sp)
        val latest = r.latest?.let { AppVer.show(it) }
        val (line, color) = when {
            r.installed == null && latest != null -> "Not installed  |  latest $latest" to MaterialTheme.colorScheme.onSurface
            r.installed == null -> (if (r.checking) "Not installed  |  checking..." else "Not installed") to MaterialTheme.colorScheme.onSurface
            r.hasUpdate -> "Installed ${r.installed}  ->  $latest available" to Color(0xFFFFB74D)
            latest != null -> "Installed ${r.installed}  |  up to date" to Color(0xFF7BE0A0)
            r.checking -> "Installed ${r.installed}  |  checking..." to MaterialTheme.colorScheme.onSurface
            else -> "Installed ${r.installed}" to MaterialTheme.colorScheme.onSurface
        }
        Text(line, fontSize = 13.sp, color = color)
        if (r.error != null && r.latest == null && !r.checking) {
            Text(r.error, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
        }
        if (r.busy) {
            if (r.note == "Downloading..." || r.note?.startsWith("Sending") == true) {
                LinearProgressIndicator(progress = { r.progress }, modifier = Modifier.fillMaxWidth())
                Text("${r.note} ${(r.progress * 100).toInt()}%", fontSize = 12.sp)
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(r.note ?: "Working...", fontSize = 12.sp)
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    r.installed == null -> Button(onClick = { model.act(r.app.pkg) }, enabled = r.latest != null) { Text("Install") }
                    r.hasUpdate -> Button(onClick = { model.act(r.app.pkg) }) { Text("Update") }
                    !win -> Button(onClick = { model.act(r.app.pkg) }) { Text("Open on device") }
                    else -> Unit
                }
                if (!win && r.installed != null && r.hasUpdate) {
                    OutlinedButton(onClick = { model.openOnDevice(r.app.pkg) }) { Text("Open on device") }
                }
            }
        }
    }
}

@Composable
private fun InstalledTab(model: AppsModel, win: Boolean) {
    val all by model.installedApps.collectAsState()
    var showSystem by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<DevApp?>(null) }
    val shown = remember(all, showSystem) { if (showSystem || win) all else all.filter { !it.system } }

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("${shown.size} apps", fontSize = 13.sp, modifier = Modifier.weight(1f))
        if (!win) {
            OutlinedButton(onClick = { showSystem = !showSystem }) { Text(if (showSystem) "System apps: shown" else "System apps: hidden") }
        }
    }
    LazyColumn {
        items(shown, key = { it.pkg + "|" + it.name }) { a ->
            FocusRow(onClick = { detail = a }) {
                Column(Modifier.weight(1f)) {
                    Text(a.name, fontWeight = FontWeight.Medium, fontSize = 15.sp)
                    if (!win) Text(a.pkg, fontSize = 11.sp)
                }
                Text(a.version.ifBlank { "" }, fontSize = 12.sp)
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }

    detail?.let { a ->
        AlertDialog(
            onDismissRequest = { detail = null },
            title = { Text(a.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!win) Text("Package: ${a.pkg}", fontSize = 13.sp)
                    Text("Version: ${a.version.ifBlank { "unknown" }}", fontSize = 13.sp)
                    if (a.system) Text("System app", fontSize = 13.sp)
                }
            },
            confirmButton = { TextButton(onClick = { detail = null }) { Text("Close") } },
            dismissButton = {
                if (!win) {
                    TextButton(onClick = {
                        model.openOnDevice(a.pkg)
                        detail = null
                    }) { Text("Open on device") }
                }
            },
        )
    }
}
