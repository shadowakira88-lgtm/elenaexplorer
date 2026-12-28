package com.elena.explorer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** One folder pair: everything new or changed in [srcPath] is copied to [dstPath]. Nothing is ever deleted at the destination. */
data class SyncJob(
    val id: String,
    val name: String,
    val srcId: String, // "local" or a paired device id
    val srcPath: String,
    val dstId: String,
    val dstPath: String,
    val everyMin: Int = 0, // 0 = only when "Sync now" is tapped, -1 = when files in the folder change, >0 = every N minutes
    val lastRun: Long = 0,
    val lastMsg: String = "",
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("n", name).put("si", srcId).put("sp", srcPath)
        .put("di", dstId).put("dp", dstPath).put("e", everyMin).put("t", lastRun).put("m", lastMsg)

    companion object {
        fun fromJson(o: JSONObject) = SyncJob(
            o.getString("id"), o.optString("n"), o.getString("si"), o.getString("sp"),
            o.getString("di"), o.getString("dp"), o.optInt("e"), o.optLong("t"), o.optString("m"),
        )
    }
}

object Sync {
    val jobs = MutableStateFlow<List<SyncJob>>(emptyList())

    /** Job id -> what it is doing right now. */
    val running = MutableStateFlow<Map<String, String>>(emptyMap())

    private val running1 = Any()

    @Volatile
    private var cancelId: String? = null
    private val active = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private var started = false

    @Synchronized
    fun start() {
        if (started) return
        started = true
        jobs.value = try {
            val a = JSONArray(Prefs.syncJson)
            (0 until a.length()).mapNotNull { try { SyncJob.fromJson(a.getJSONObject(it)) } catch (e: Exception) { null } }
        } catch (e: Exception) {
            emptyList()
        }
        appScope.launch(Dispatchers.IO) {
            // nothing to look at unless a job runs on a timer: then wake up once a minute, otherwise hardly ever
            while (isActive) {
                delay(if (jobs.value.any { it.everyMin > 0 }) 60_000 else 15 * 60_000L)
                tick()
            }
        }
        refreshWatchers()
        // catch up with what changed while the app was closed
        appScope.launch(Dispatchers.IO) {
            delay(8_000)
            for (j in jobs.value) if (j.everyMin < 0 && j.srcId == "local") runNow(j.id)
        }
    }

    // ---- "when files change": the system tells us, nothing is polled ----
    private val observers = ArrayList<android.os.FileObserver>()
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val pending = HashMap<String, Runnable>()

    @Synchronized
    private fun refreshWatchers() {
        observers.forEach { try { it.stopWatching() } catch (e: Exception) { } }
        observers.clear()
        for (j in jobs.value) {
            if (j.everyMin >= 0 || j.srcId != "local") continue
            var n = 0
            fun add(dir: java.io.File, depth: Int) {
                if (n >= 400) return
                n++
                val mask = android.os.FileObserver.CREATE or android.os.FileObserver.CLOSE_WRITE or android.os.FileObserver.MOVED_TO
                @Suppress("DEPRECATION")
                val o = object : android.os.FileObserver(dir.absolutePath, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == null || path.endsWith(".elpart") || path.endsWith(".moving")) return
                        changed(j.id, event and android.os.FileObserver.CREATE != 0 && java.io.File(dir, path).isDirectory)
                    }
                }
                try { o.startWatching(); observers.add(o) } catch (e: Exception) { }
                if (depth < 8) dir.listFiles()?.filter { it.isDirectory }?.forEach { add(it, depth + 1) }
            }
            val root = java.io.File(j.srcPath)
            if (root.isDirectory) add(root, 0)
        }
    }

    /** Something changed in a watched folder: wait until it has been quiet for 30 seconds (files may still be arriving), then copy. */
    private fun changed(id: String, newDir: Boolean) {
        handler.post {
            pending.remove(id)?.let { handler.removeCallbacks(it) }
            val r = Runnable {
                pending.remove(id)
                if (Prefs.bgOnlyDl && !AppFg.on.value) return@Runnable // battery saver: it catches up when the app opens
                if (newDir) appScope.launch(Dispatchers.IO) { refreshWatchers() }
                if (jobs.value.any { it.id == id && it.everyMin < 0 }) runNow(id)
            }
            pending[id] = r
            handler.postDelayed(r, 30_000)
        }
    }

    private fun persist(l: List<SyncJob>) {
        appScope.launch(Dispatchers.IO) { refreshWatchers() }
        val a = JSONArray()
        l.forEach { a.put(it.toJson()) }
        Prefs.syncJson = a.toString()
        jobs.value = l
    }

    @Synchronized
    fun add(j: SyncJob) = persist(jobs.value + j)

    @Synchronized
    fun remove(id: String) {
        stop(id)
        persist(jobs.value.filterNot { it.id == id })
    }

    @Synchronized
    fun update(id: String, f: (SyncJob) -> SyncJob) = persist(jobs.value.map { if (it.id == id) f(it) else it })

    private val stopped = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun stop(id: String) {
        stopped += id
    }

    /** Called every minute: starts the jobs whose time has come. */
    fun tick() {
        if (Prefs.bgOnlyDl && !AppFg.on.value) return
        val now = System.currentTimeMillis()
        for (j in jobs.value) {
            if (j.everyMin > 0 && j.id !in running.value && now - j.lastRun >= j.everyMin * 60_000L) runNow(j.id)
        }
    }

    fun runNow(id: String) {
        if (active[id]?.isActive == true) return
        setProgress(id, "Waiting...")
        try { ExplorerService.start(App.instance) } catch (e: Exception) { }
        val job = appScope.launch(Dispatchers.IO) {
            val j = jobs.value.firstOrNull { it.id == id } ?: return@launch
            // one backup at a time: phones and boxes are slow enough already
            synchronized(running1) {
                stopped -= id
                var msg: String
                val st = Stats()
                try {
                    setProgress(id, "Starting...")
                    val src = sourceOf(j.srcId)
                    val dst = sourceOf(j.dstId)
                    try {
                        dst.mkdir(j.dstPath)
                    } catch (e: SourceException) {
                        if (e.status != 409) throw e
                    }
                    syncDir(id, src, j.srcPath, dst, j.dstPath, st)
                    msg = if (st.errors.isEmpty()) "Done: ${st.copied} file(s) copied, ${fmtSize(st.bytes)}, ${st.same} already up to date"
                    else "Done with ${st.errors.size} problem(s): ${st.errors.first()} (${st.copied} copied)"
                } catch (e: CancellationException) {
                    msg = "Stopped (${st.copied} copied)"
                } catch (e: Exception) {
                    AppLog.add("sync", "Sync ${j.name} failed", e)
                    msg = "Failed: ${e.message ?: e}" + if (st.copied > 0) " (${st.copied} copied before)" else ""
                }
                val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
                update(id) { it.copy(lastRun = System.currentTimeMillis(), lastMsg = "$stamp  $msg") }
                running.value = running.value - id
            }
        }
        active[id] = job
        job.invokeOnCompletion { active.remove(id); running.value = running.value - id }
    }

    private class Stats {
        var copied = 0
        var same = 0
        var bytes = 0L
        val errors = ArrayList<String>()
    }

    private fun setProgress(id: String, text: String) {
        running.value = running.value + (id to text)
    }

    private fun syncDir(id: String, src: FileSource, sp: String, dst: FileSource, dp: String, st: Stats) {
        val sl = src.list(sp)
        val dmap = try {
            dst.list(dp).associateBy { it.name }
        } catch (e: SourceException) {
            if (e.status == 404) emptyMap() else throw e
        }
        for (e in sl) {
            if (id in stopped) throw CancellationException()
            if (e.name.endsWith(".elpart") || e.name.endsWith(".moving")) continue
            val d = dmap[e.name]
            val target = joinPath(dp, e.name)
            try {
                if (e.dir) {
                    if (d != null && !d.dir) {
                        st.errors += "${e.name}: a file with this name is in the way"
                        continue
                    }
                    if (d == null) {
                        try {
                            dst.mkdir(target)
                        } catch (x: SourceException) {
                            if (x.status != 409) throw x
                        }
                    }
                    syncDir(id, src, e.path, dst, target, st)
                } else {
                    val same = d != null && !d.dir && d.size == e.size && d.mtime >= e.mtime - 2000
                    if (same) {
                        st.same++
                    } else {
                        setProgress(id, "Copying ${e.name} (${st.copied} done)")
                        src.openRead(e.path).use { ins -> dst.write(target, e.size, e.mtime, ins) }
                        st.copied++
                        st.bytes += e.size
                    }
                }
            } catch (x: CancellationException) {
                throw x
            } catch (x: Exception) {
                // a device that cannot be reached ends the whole run, a single bad file does not
                if (x is SourceException && x.status == 0) throw x
                st.errors += "${e.name}: ${x.message ?: x}"
                AppLog.add("sync", "Cannot copy ${e.path}", x)
            }
        }
    }

    fun everyLabel(m: Int) = when (m) {
        0 -> "Manual"
        -1 -> "When files change"
        15 -> "Every 15 min"
        60 -> "Every hour"
        360 -> "Every 6 hours"
        else -> "Every day"
    }

    fun nextEvery(m: Int) = when (m) {
        0 -> -1
        -1 -> 15
        15 -> 60
        60 -> 360
        360 -> 1440
        else -> 0
    }
}

@Composable
fun SyncScreen(onBack: () -> Unit) {
    val jobs by Sync.jobs.collectAsState()
    val running by Sync.running.collectAsState()
    val peers by Prefs.peers.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SyncJob?>(null) }
    BackHandler { onBack() }

    fun labelOf(id: String) = if (id == "local") "This phone" else peers.firstOrNull { it.id == id }?.name ?: "(removed device)"

    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onBack) { Text("<") }
            Text("Folder sync backup", fontSize = 22.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onBackground)
        }
        Text(
            "New and changed files in the first folder are copied to the second folder. Files you delete are NEVER deleted in the backup.",
            fontSize = 13.sp,
        )
        Button(onClick = { adding = true }, Modifier.fillMaxWidth()) { Text("Add folder backup") }
        if (jobs.isEmpty()) Text("No backup yet.", fontSize = 14.sp)
        jobs.forEach { j ->
            val busy = running[j.id]
            SectionCard(j.name) {
                Text("${labelOf(j.srcId)}: ${j.srcPath}", fontSize = 12.sp)
                Text("backed up to", fontSize = 12.sp)
                Text("${labelOf(j.dstId)}: ${j.dstPath}", fontSize = 12.sp)
                Text(busy ?: j.lastMsg.ifBlank { "Never synced yet" }, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (busy == null) Button(onClick = { Sync.runNow(j.id) }) { Text("Sync now") }
                    else OutlinedButton(onClick = { Sync.stop(j.id) }) { Text("Stop") }
                    OutlinedButton(onClick = { Sync.update(j.id) { it.copy(everyMin = Sync.nextEvery(it.everyMin)) } }) { Text(Sync.everyLabel(j.everyMin)) }
                    TextButton(onClick = { deleting = j }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }

    if (adding) AddSyncFlow(onClose = { adding = false })

    deleting?.let { j ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Remove this backup job?") },
            text = { Text("Only the job is removed. No file is deleted, neither here nor in the backup.") },
            confirmButton = { TextButton(onClick = { Sync.remove(j.id); deleting = null }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun AddSyncFlow(onClose: () -> Unit) {
    val peers by Prefs.peers.collectAsState()
    var push by remember { mutableStateOf(true) } // true: this phone -> device
    var peer by remember { mutableStateOf<Peer?>(null) }
    var firstPath by remember { mutableStateOf<String?>(null) }
    val local = LocalSource

    val p = peer
    if (p == null) {
        AlertDialog(
            onDismissRequest = onClose,
            title = { Text("Backup with which device?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (peers.isEmpty()) Text("No paired device yet.")
                    Row {
                        OutlinedButton(onClick = { push = !push }) { Text(if (push) "This phone -> device" else "Device -> this phone") }
                    }
                    peers.forEach { d -> TextButton(onClick = { peer = d }) { Text(d.name) } }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
        )
        return
    }
    val remote = remember(p.id) { RemoteSource(p.id) }
    val srcSide: FileSource = if (push) local else remote
    val dstSide: FileSource = if (push) remote else local
    val fp = firstPath
    if (fp == null) {
        FolderPicker(srcSide, onPick = { path, _ -> firstPath = path }, onClose = onClose, title = "Folder to back up (on ${srcSide.label})")
    } else {
        FolderPicker(dstSide, onPick = { path, _ ->
            val j = SyncJob(
                UUID.randomUUID().toString(), nameOf(fp).ifBlank { fp }, srcSide.id, fp, dstSide.id, path,
            )
            Sync.add(j)
            toast("Backup added. Tap Sync now")
            onClose()
        }, onClose = onClose, title = "Backup into (on ${dstSide.label})")
    }
}
