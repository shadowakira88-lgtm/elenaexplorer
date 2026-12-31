package com.elena.explorer

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class SortBy(val label: String) {
    NAME("Name (A-Z)"),
    NAME_DESC("Name (Z-A)"),
    TYPE("Type (mp4, mkv, srt...)"),
    DATE("Newest first"),
    SIZE("Largest first"),
}

/** Compares names the way a person reads them: "E2" comes before "E10". */
private val naturalOrder = Comparator<String> { a, b ->
    var i = 0
    var j = 0
    var r = 0
    while (r == 0 && i < a.length && j < b.length) {
        if (a[i].isDigit() && b[j].isDigit()) {
            var ie = i
            while (ie < a.length && a[ie].isDigit()) ie++
            var je = j
            while (je < b.length && b[je].isDigit()) je++
            val na = a.substring(i, ie).trimStart('0')
            val nb = b.substring(j, je).trimStart('0')
            r = if (na.length != nb.length) na.length - nb.length else na.compareTo(nb)
            i = ie
            j = je
        } else {
            r = a[i].compareTo(b[j])
            i++
            j++
        }
    }
    if (r != 0) r else (a.length - i) - (b.length - j)
}

private fun extOf(e: FEntry): String = if (e.dir) "" else e.name.substringAfterLast('.', "").lowercase()

fun sortEntries(list: List<FEntry>, by: SortBy): List<FEntry> {
    val byName = Comparator<FEntry> { a, b -> naturalOrder.compare(a.name.lowercase(), b.name.lowercase()) }
    val dirsFirst = compareBy<FEntry> { !it.dir }
    val cmp: Comparator<FEntry> = when (by) {
        SortBy.NAME -> dirsFirst.then(byName)
        SortBy.NAME_DESC -> dirsFirst.then(byName.reversed())
        SortBy.TYPE -> dirsFirst.thenBy { extOf(it) }.then(byName)
        SortBy.DATE -> dirsFirst.thenBy { -it.mtime }
        SortBy.SIZE -> dirsFirst.thenBy { -it.size }
    }
    return list.sortedWith(cmp)
}

private val STANDARD_DIRS = setOf(
    "movies", "music", "pictures", "dcim", "download", "downloads", "documents", "podcasts",
    "ringtones", "alarms", "notifications", "audiobooks", "recordings",
)

/** Android recreates these folders by itself; when one is empty it is only clutter, so it is left out of the list. */
private suspend fun dropEmptyStandard(s: FileSource, l: List<FEntry>): List<FEntry> = kotlinx.coroutines.coroutineScope {
    val cands = l.filter { it.dir && it.name.lowercase() in STANDARD_DIRS }
    if (cands.isEmpty()) return@coroutineScope l
    val empty = cands.map { e ->
        async { e.path to (try { s.list(e.path).isEmpty() } catch (x: Exception) { false }) }
    }.map { it.await() }.filter { it.second }.map { it.first }.toSet()
    l.filterNot { it.path in empty }
}

class PaneState(initial: FileSource) {
    var source by mutableStateOf(initial)
    var path by mutableStateOf<String?>(null)
    var entries by mutableStateOf<List<FEntry>>(emptyList())
    var roots by mutableStateOf<List<RootInfo>>(emptyList())
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var selected by mutableStateOf<Set<String>>(emptySet())
    var cursor by mutableStateOf(0)
    private var gen = 0
    private var job: Job? = null

    /** Where each folder was scrolled to (first visible row and its offset), so Back returns to the same place. */
    val scrollMem = HashMap<String, Pair<Int, Int>>()

    /** The folder we just left with Up: shown in view when nothing was remembered for the parent. */
    var cameFrom: String? = null

    /** Set when this folder was opened from a favourite: Back/Up from it returns to the storage list. */
    var favRoot: String? = null

    fun goFav(p: String) {
        favRoot = p
        go(p)
    }

    fun switchTo(s: FileSource) {
        favRoot = null
        source = s
        path = null
        entries = emptyList()
        roots = emptyList()
        go(null)
    }

    fun go(p: String?) {
        if (p == null) favRoot = null
        gen++
        val my = gen
        job?.cancel()
        selected = emptySet()
        loading = true
        error = null
        val s = source
        job = appScope.launch {
            try {
                var target: String? = p
                if (target == null) {
                    val r = withContext(Dispatchers.IO) { s.roots() }
                    if (my != gen) return@launch
                    roots = r.filterNot { Prefs.isViewHidden(s.id, it.path) }
                }
                val t: String? = target
                if (t == null) {
                    path = null
                    entries = emptyList()
                    cursor = 0
                } else {
                    var l = withContext(Dispatchers.IO) { s.list(t) }
                    l = l.filterNot { it.dir && Prefs.isViewHidden(s.id, it.path) }
                    if (Prefs.hideEmptyStd) l = withContext(Dispatchers.IO) { dropEmptyStandard(s, l) }
                    if (my != gen) return@launch
                    if (path != t) cursor = 0
                    entries = l
                    cursor = cursor.coerceIn(0, maxOf(0, l.size - 1))
                    path = t
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (my == gen) error = e.message ?: e.toString()
                // a folder that cannot be opened: the storage may have been unplugged, so read the storage list again
                val failed = p
                if (failed != null && my == gen) {
                    try {
                        val fresh = withContext(Dispatchers.IO) { s.roots() }.filterNot { Prefs.isViewHidden(s.id, it.path) }
                        if (my == gen) {
                            roots = fresh
                            if (fresh.none { failed == it.path || failed.startsWith(it.path.trimEnd('/') + "/") }) {
                                path = null
                                entries = emptyList()
                                cursor = 0
                                error = null
                                toast("That storage is no longer connected. The list was refreshed")
                            }
                        }
                    } catch (x: Exception) {
                    }
                }
            } finally {
                if (my == gen) loading = false
            }
        }
    }

    fun refresh() = go(path)

    fun canGoUp(): Boolean {
        val p = path ?: return false
        return true
    }

    fun up() {
        val p = path ?: return
        cameFrom = p
        if (favRoot != null && p == favRoot) {
            go(null)
            return
        }
        if (roots.any { it.path == p }) {
            go(null)
        } else {
            go(parentOf(p))
        }
    }

    fun toggle(p: String) {
        selected = if (p in selected) selected - p else selected + p
    }
}

object Panes {
    val a = PaneState(LocalSource)
    val b = PaneState(LocalSource)

    /** One pane when the explorer is opened for this phone; two when browsing a paired device. */
    var dual by mutableStateOf(false)
}

object Clip {
    var src by mutableStateOf<FileSource?>(null)
    var items by mutableStateOf<List<FEntry>>(emptyList())
    var move by mutableStateOf(false)

    fun set(s: FileSource, list: List<FEntry>, mv: Boolean) {
        src = s
        items = list
        move = mv
    }

    fun clear() {
        src = null
        items = emptyList()
    }
}

sealed class Dlg {
    class Rename(val pane: PaneState, val e: FEntry) : Dlg()
    class NewFolder(val pane: PaneState) : Dlg()
    class Delete(val pane: PaneState, val list: List<FEntry>) : Dlg()
    class AskSeason1(val pane: PaneState, val folders: List<FEntry>) : Dlg()
    class SpecialRename2(val pane: PaneState, val sel: List<FEntry>) : Dlg()
    class SpecialRename(val pane: PaneState, val plans: List<SpecialRename.Plan>, val skipped: Int) : Dlg()
    class Conflict(
        val src: FileSource,
        val list: List<FEntry>,
        val dst: FileSource,
        val dstDir: String,
        val move: Boolean,
    ) : Dlg()

    class FileMenu(val pane: PaneState, val e: FEntry) : Dlg()
    class Viewer(val src: FileSource, val items: List<FEntry>, val start: Int, val full: Boolean) : Dlg()
    class Info(val src: FileSource, val e: FEntry) : Dlg()
    class Devices(val pane: PaneState) : Dlg()
    class Actions(val pane: PaneState) : Dlg()
    /** Choose where to hide storages or folders: only in my list, or from the paired devices. */
    class HideChoice(val pane: PaneState, val paths: List<String>, val storage: Boolean) : Dlg()
}

private fun startTransfer(src: FileSource, list: List<FEntry>, dstPane: PaneState, move: Boolean, onDlg: (Dlg) -> Unit) {
    val dstDir = dstPane.path
    if (dstDir == null) {
        toast("Open a folder in the destination first")
        return
    }
    val dst = dstPane.source
    appScope.launch {
        val conflict = withContext(Dispatchers.IO) {
            try {
                list.any { e ->
                    val t = joinPath(dstDir, e.name)
                    (src.id == dst.id && t == e.path) || dst.stat(t) != null
                }
            } catch (x: Exception) {
                false
            }
        }
        if (conflict) {
            onDlg(Dlg.Conflict(src, list, dst, dstDir, move))
        } else {
            Transfers.transfer(src, list, dst, dstDir, move, Policy.KEEP_BOTH)
            if (move) Clip.clear()
        }
    }
}

fun openFile(ctx: Context, src: FileSource, e: FEntry) {
    appScope.launch {
        try {
            val f: File = if (src.id == "local") {
                File(e.path)
            } else {
                if (e.size > 300L * 1024 * 1024) {
                    toast("File is big - copy it to this phone first")
                    return@launch
                }
                toast("Downloading ${e.name}...")
                withContext(Dispatchers.IO) {
                    val dir = File(ctx.cacheDir, "open")
                    dir.deleteRecursively()
                    dir.mkdirs()
                    val out = File(dir, e.name)
                    src.openRead(e.path).use { i -> out.outputStream().use { o -> i.copyTo(o, 256 * 1024) } }
                    out
                }
            }
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (ex: Exception) {
            toast(ex.message ?: "Cannot open this file")
        }
    }
}

@androidx.annotation.DrawableRes
fun iconFor(e: FEntry): Int {
    if (e.dir) return R.drawable.ph_folder
    return when (e.name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic" -> R.drawable.ph_file_image
        "mp4", "mkv", "avi", "mov", "webm", "3gp" -> R.drawable.ph_file_video
        "mp3", "m4a", "wav", "flac", "ogg", "aac" -> R.drawable.ph_file_audio
        "zip", "rar", "7z", "tar", "gz" -> R.drawable.ph_file_zip
        "apk" -> R.drawable.ph_package
        else -> R.drawable.ph_file
    }
}

/** Looks through the folders for "Special rename"; asks first when season-less files sit in a folder that has seasons but no season 1. */
private fun startSpecialRename(p: PaneState, folders: List<FEntry>, assumeS1: Boolean?, onDlg: (Dlg) -> Unit) {
    val ps = p.source
    appScope.launch {
        try {
            val r = withContext(Dispatchers.IO) { SpecialRename.plan(ps, folders, assumeS1) }
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (r.ask) onDlg(Dlg.AskSeason1(p, folders))
                else if (r.plans.isEmpty()) toast("Nothing to rename: no file with an episode (like S01E02, Season 2 Episode 1 or Ep1) needs a new name")
                else onDlg(Dlg.SpecialRename(p, r.plans, r.skipped))
            }
        } catch (ex: Exception) {
            toast(ex.message ?: "Could not look in the folder")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExplorerScreen(onBack: () -> Unit, onSettings: () -> Unit = {}, onGallery: (String, Album?) -> Unit = { _, _ -> }) {
    val ctx = LocalContext.current
    val a = Panes.a
    val b = Panes.b
    var active by remember { mutableStateOf(0) }
    var dual by Panes::dual
    var sortBy by remember { mutableStateOf(SortBy.NAME) }
    var sortMenu by remember { mutableStateOf(false) }
    var dlg by remember { mutableStateOf<Dlg?>(null) }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val tick by Transfers.doneTick.collectAsState()

    LaunchedEffect(Unit) {
        if (a.path == null && a.roots.isEmpty() && !a.loading) a.go(null)
        if (b.path == null && b.roots.isEmpty() && !b.loading) b.go(null)
    }
    LaunchedEffect(tick) {
        if (tick > 0) {
            a.refresh()
            b.refresh()
        }
    }

    fun runAct(act: Act) {
        val pane = if (active == 0) a else b
        val other = if (active == 0) b else a
        val list = if (pane.path == null) emptyList() else sortEntries(pane.entries, sortBy)
        val cur = list.getOrNull(pane.cursor)
        val sel = pane.entries.filter { it.path in pane.selected }
        val targets = if (sel.isNotEmpty()) sel else listOfNotNull(cur)
        when (act) {
            Act.CURSOR_UP -> if (pane.cursor <= 0) {
                // already on the first row: go up to Up / Refresh / New / panes / Sort
                KeyBus.toolbar = true
                KNav.move(0)
            } else pane.cursor = pane.cursor - 1
            Act.CURSOR_DOWN -> {
                val n = if (pane.path == null) pane.roots.size + Favs.forSource(pane.source.id).size else list.size
                pane.cursor = (pane.cursor + 1).coerceAtMost(maxOf(0, n - 1))
            }
            Act.OPEN -> {
                if (pane.path == null) {
                    val favs = Favs.forSource(pane.source.id)
                    val rr = pane.roots.getOrNull(pane.cursor)
                    if (rr != null) pane.go(rr.path)
                    else favs.getOrNull(pane.cursor - pane.roots.size)?.let { pane.goFav(it.path) }
                } else if (cur != null) {
                    if (cur.dir) pane.go(cur.path) else dlg = Dlg.FileMenu(pane, cur)
                }
            }
            Act.GO_UP -> if (pane.canGoUp()) pane.up()
            Act.SELECT -> if (cur != null) {
                pane.toggle(cur.path)
                pane.cursor = (pane.cursor + 1).coerceAtMost(maxOf(0, list.size - 1))
            }
            Act.SELECT_ALL -> pane.selected = pane.entries.map { it.path }.toSet()
            Act.SWITCH_PANE -> active = 1 - active
            Act.SWITCH_DEVICE -> dlg = Dlg.Devices(pane)
            Act.MENU -> dlg = Dlg.Actions(pane)
            Act.TOGGLE_PANES -> dual = !dual
            Act.COPY -> if (targets.isNotEmpty()) {
                Clip.set(pane.source, targets, false)
                pane.selected = emptySet()
                toast("Copied ${targets.size} - open a folder and use Paste")
            }
            Act.CUT -> if (targets.isNotEmpty()) {
                Clip.set(pane.source, targets, true)
                pane.selected = emptySet()
                toast("Cut ${targets.size} - open a folder and use Paste")
            }
            Act.PASTE -> {
                val cs = Clip.src
                if (cs != null && Clip.items.isNotEmpty()) startTransfer(cs, Clip.items, pane, Clip.move) { dlg = it }
            }
            Act.COPY_OTHER -> if (targets.isNotEmpty()) {
                startTransfer(pane.source, targets, other, false) { dlg = it }
                pane.selected = emptySet()
            }
            Act.MOVE_OTHER -> if (targets.isNotEmpty()) {
                startTransfer(pane.source, targets, other, true) { dlg = it }
                pane.selected = emptySet()
            }
            Act.RENAME -> if (cur != null) dlg = Dlg.Rename(pane, cur)
            Act.DELETE -> if (targets.isNotEmpty()) dlg = Dlg.Delete(pane, targets)
            Act.NEW_FOLDER -> if (pane.path != null) dlg = Dlg.NewFolder(pane)
            Act.REFRESH -> pane.refresh()
        }
    }
    DisposableEffect(Unit) {
        KeyBus.explorerActive = true
        onDispose {
            KeyBus.explorerActive = false
            KeyBus.toolbar = false
        }
    }
    LaunchedEffect(Unit) { KeyBus.events.collect { runAct(it) } }

    val activePane = if (active == 0) a else b
    BackHandler {
        when {
            activePane.selected.isNotEmpty() -> activePane.selected = emptySet()
            activePane.canGoUp() -> activePane.up()
            else -> onBack()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Shadow Explorer", fontSize = 18.sp) },
                navigationIcon = { TextButton(onClick = onBack) { Text("<") } },
                actions = {
                    // selected folders become albums in the Gallery; with nothing selected it just opens the Gallery
                    TextButton(onClick = {
                        val gp = if (active == 0) a else b
                        val dirs = gp.entries.filter { it.path in gp.selected && it.dir }
                        if (dirs.isEmpty()) {
                            // inside a folder: show it like the Gallery does; at the top: the Gallery itself
                            val here = gp.path
                            onGallery(gp.source.id, here?.let { Album(gp.source.id, it, it.trimEnd('/').substringAfterLast('/').ifEmpty { gp.source.label }) })
                        } else {
                            dirs.forEach { Albums.add(gp.source.id, it.path, it.name) }
                            gp.selected = emptySet()
                            toast(if (dirs.size == 1) "Added to Gallery" else "${dirs.size} folders added to Gallery")
                        }
                    }) { PhIcon(R.drawable.ph_images, size = 24.dp) }
                    TextButton(onClick = { dual = !dual }) { Text(if (dual) "1 pane" else "2 panes") }
                    Box {
                        TextButton(onClick = { sortMenu = true }) { Text("Sort") }
                        DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                            SortBy.values().forEach { s ->
                                DropdownMenuItem(
                                    text = { Text((if (s == sortBy) "* " else "") + s.label) },
                                    onClick = {
                                        sortBy = s
                                        sortMenu = false
                                    },
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            IncomingBar(activePane)
            TransferBar()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (landscape && dual) {
                    Row(Modifier.fillMaxSize()) {
                        PaneView(a, b, active == 0, sortBy, { active = 0 }, { dlg = it }, Modifier.weight(1f).fillMaxHeight())
                        PaneView(b, a, active == 1, sortBy, { active = 1 }, { dlg = it }, Modifier.weight(1f).fillMaxHeight())
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        if (dual || active == 0) {
                            PaneView(a, b, active == 0, sortBy, { active = 0 }, { dlg = it }, Modifier.weight(1f).fillMaxWidth())
                        }
                        if (dual || active == 1) {
                            PaneView(b, a, active == 1, sortBy, { active = 1 }, { dlg = it }, Modifier.weight(1f).fillMaxWidth())
                        }
                    }
                }
            }
            KeyLegend()
        }
    }

    when (val d = dlg) {
        null -> {}
        is Dlg.SpecialRename -> AlertDialog(
            onDismissRequest = { dlg = null },
            title = { Text("Special rename") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${d.plans.size} file(s) will be named after their folder with the season and episode, subtitles included.", fontSize = 13.sp)
                    d.plans.take(3).forEach { Text(it.oldName + "\n-> " + it.newName, fontSize = 12.sp) }
                    if (d.skipped > 0) Text("${d.skipped} other file(s) are left as they are (no episode found, or the new name is already taken).", fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    dlg = null
                    val ps = d.pane.source
                    appScope.launch {
                        var ok = 0
                        var bad = 0
                        withContext(Dispatchers.IO) {
                            d.plans.forEach {
                                try { ps.rename(it.from, it.to); ok++ } catch (ex: Exception) { bad++ }
                            }
                        }
                        toast(if (bad == 0) "Renamed $ok file(s)" else "Renamed $ok, $bad failed")
                        d.pane.selected = emptySet()
                        d.pane.refresh()
                    }
                }) { Text("Rename") }
            },
            dismissButton = { TextButton(onClick = { dlg = null }) { Text("Cancel") } },
        )
        is Dlg.AskSeason1 -> AlertDialog(
            onDismissRequest = { dlg = null },
            title = { Text("Is this season 1?") },
            text = { Text("This folder has files of later seasons but none of season 1, and some files have an episode number without a season. Are those files season 1?", fontSize = 13.sp) },
            confirmButton = { TextButton(onClick = { dlg = null; startSpecialRename(d.pane, d.folders, true) { dlg = it } }) { Text("Yes, season 1") } },
            dismissButton = { TextButton(onClick = { dlg = null; startSpecialRename(d.pane, d.folders, false) { dlg = it } }) { Text("No, keep Ep") } },
        )
        is Dlg.SpecialRename2 -> TextPrompt(
            title = { Text("Season and first episode, like: 2 5") },
            initial = "1 1",
            confirmLabel = "Next",
            numeric = false,
            onDismiss = { dlg = null },
            onConfirm = { txt ->
                val nums = Regex("\\d+").findAll(txt).map { it.value.toInt() }.toList()
                dlg = null
                if (nums.size < 2) {
                    toast("Type the season and the first episode, like: 2 5")
                } else {
                    val ps = d.pane.source
                    appScope.launch {
                        try {
                            val (plans, skipped) = withContext(Dispatchers.IO) { SpecialRename.plan2(ps, d.sel, nums[0], nums[1]) }
                            withContext(kotlinx.coroutines.Dispatchers.Main) {
                                if (plans.isEmpty()) toast("Nothing to rename: choose video files, or a folder that has videos")
                                else dlg = Dlg.SpecialRename(d.pane, plans, skipped)
                            }
                        } catch (ex: Exception) {
                            toast(ex.message ?: "Could not look in the folder")
                        }
                    }
                }
            },
        )
        is Dlg.Rename -> TextPrompt(
            title = { Text("Rename") },
            initial = d.e.name,
            confirmLabel = "Rename",
            onDismiss = { dlg = null },
            onConfirm = { nm ->
                val newName = nm.trim()
                dlg = null
                if (newName.isEmpty() || newName.contains('/')) {
                    toast("Invalid name")
                } else if (newName != d.e.name) {
                    val parent = parentOf(d.e.path)
                    if (parent != null) {
                        appScope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    d.pane.source.rename(d.e.path, joinPath(parent, newName))
                                }
                                d.pane.refresh()
                            } catch (ex: Exception) {
                                toast(ex.message ?: "Rename failed")
                            }
                        }
                    }
                }
            },
        )
        is Dlg.NewFolder -> TextPrompt(
            title = { Text("New folder name") },
            initial = "",
            confirmLabel = "Create",
            onDismiss = { dlg = null },
            onConfirm = { nm ->
                val newName = nm.trim()
                val dir = d.pane.path
                dlg = null
                if (newName.isEmpty() || newName.contains('/') || dir == null) {
                    toast("Invalid name")
                } else {
                    appScope.launch {
                        try {
                            withContext(Dispatchers.IO) { d.pane.source.mkdir(joinPath(dir, newName)) }
                            d.pane.refresh()
                        } catch (ex: Exception) {
                            toast(ex.message ?: "Could not create folder")
                        }
                    }
                }
            },
        )
        is Dlg.Devices -> DevicePicker(d.pane) { dlg = null }
        is Dlg.HideChoice -> {
            val n = d.paths.size
            val what = if (d.storage) (if (n == 1) "this storage" else "$n storages") else (if (n == 1) "this folder" else "$n folders")
            val run = { share: Boolean ->
                dlg = null
                val hs = d.pane.source
                appScope.launch {
                    try {
                        if (share) withContext(Dispatchers.IO) { d.paths.forEach { hs.setShareHidden(it, true) } }
                        else d.paths.forEach { Prefs.setViewHidden(hs.id, it, true) }
                        toast(if (share) "Hidden from paired devices. Show it again in Settings of the device that owns it" else "Hidden in this list. Show it again in Settings")
                        d.pane.selected = emptySet()
                        d.pane.refresh()
                    } catch (ex: Exception) {
                        toast(ex.message ?: "Could not hide")
                    }
                }
            }
            AlertDialog(
                onDismissRequest = { dlg = null },
                title = { Text("Hide $what") },
                text = {
                    Column {
                        FocusRow({ run(false) }) {
                            Column {
                                Text("Hide in my list", fontWeight = FontWeight.Medium)
                                Text("Only on this phone. Other devices still see it.", fontSize = 12.sp)
                            }
                        }
                        FocusRow({ run(true) }) {
                            Column {
                                Text("Hide from paired devices", fontWeight = FontWeight.Medium)
                                Text("The device that owns it stops showing it to the others. The owner still sees it.", fontSize = 12.sp)
                            }
                        }
                    }
                },
                confirmButton = {},
                dismissButton = { TextButton(onClick = { dlg = null }) { Text("Cancel") } },
            )
        }
        is Dlg.Actions -> {
            val pane = d.pane
            val list = if (pane.path == null) emptyList() else sortEntries(pane.entries, sortBy)
            val cur = list.getOrNull(pane.cursor)
            val hasSel = pane.selected.isNotEmpty()
            val doAct = { a: Act ->
                dlg = null
                runAct(a)
            }
            AlertDialog(
                onDismissRequest = { dlg = null },
                title = {
                    Text(
                        if (hasSel) "${pane.selected.size} selected" else (cur?.name ?: "Actions"),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (cur != null || pane.path == null) FocusRow({ doAct(Act.OPEN) }) { Text("Open") }
                        if (cur != null) FocusRow({ doAct(Act.SELECT) }) { Text("Select / unselect") }
                        FocusRow({ doAct(Act.SELECT_ALL) }) { Text("Select all") }
                        if (cur != null || hasSel) {
                            FocusRow({ doAct(Act.COPY) }) { Text("Copy") }
                            FocusRow({ doAct(Act.CUT) }) { Text("Cut") }
                            FocusRow({
                                dlg = null
                                shareFiles(ctx, pane.source, if (hasSel) pane.entries.filter { it.path in pane.selected } else listOfNotNull(cur))
                            }) { Text("Share") }
                        }
                        if (Clip.items.isNotEmpty() && pane.path != null) {
                            FocusRow({ doAct(Act.PASTE) }) { Text("Paste here (${Clip.items.size})") }
                        }
                        if (cur != null || hasSel) {
                            FocusRow({ doAct(Act.COPY_OTHER) }) { Text("Copy to other pane") }
                            FocusRow({ doAct(Act.MOVE_OTHER) }) { Text("Move to other pane") }
                        }
                        if (cur != null) FocusRow({ doAct(Act.RENAME) }) { Text("Rename") }
                        if (cur != null && cur.dir) FocusRow({ dlg = Dlg.HideChoice(pane, listOf(cur.path), false) }) { Text("Hide this folder") }
                        if (pane.path == null) pane.roots.getOrNull(pane.cursor)?.let { rr ->
                            FocusRow({ dlg = Dlg.HideChoice(pane, listOf(rr.path), true) }) { Text("Hide this storage") }
                        }
                        if (cur != null || hasSel) {
                            FocusRow({ doAct(Act.DELETE) }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                        }
                        if (pane.path != null) FocusRow({ doAct(Act.NEW_FOLDER) }) { Text("New folder") }
                        if (pane.path != null) {
                            val here = pane.path!!
                            FocusRow({
                                dlg = null
                                toggleFav(pane, here)
                            }) { Text(if (Favs.isFav(pane.source.id, here)) "Remove this folder from favourites" else "Add this folder to favourites") }
                        } else {
                            val fav = Favs.forSource(pane.source.id).getOrNull(pane.cursor - pane.roots.size)
                            if (fav != null) FocusRow({
                                dlg = null
                                Favs.remove(fav.src, fav.path)
                                toast("Removed \"${fav.name}\" from favourites (the folder is not deleted)")
                            }) { Text("Remove \"${fav.name}\" from favourites") }
                        }
                        FocusRow({ doAct(Act.REFRESH) }) { Text("Refresh") }
                        FocusRow({ doAct(Act.SWITCH_DEVICE) }) { Text("Switch device") }
                        FocusRow({ doAct(Act.SWITCH_PANE) }) { Text("Go to the other pane") }
                        FocusRow({ doAct(Act.TOGGLE_PANES) }) { Text(if (dual) "Show 1 pane" else "Show 2 panes") }
                        FocusRow({
                            val v = SortBy.values()
                            sortBy = v[(sortBy.ordinal + 1) % v.size]
                            dlg = null
                        }) { Text("Sort by: ${sortBy.label} (tap to change)") }
                        FocusRow({
                            dlg = null
                            onSettings()
                        }) { Text("Settings") }
                        FocusRow({
                            dlg = null
                            onBack()
                        }) { Text("Back to home screen") }
                    }
                },
                confirmButton = { TextButton(onClick = { dlg = null }) { Text("Close") } },
            )
        }
        is Dlg.Delete -> AlertDialog(
            onDismissRequest = { dlg = null },
            title = { Text("Delete ${d.list.size} item(s)?") },
            text = { Text("This cannot be undone.\n\n" + d.list.take(5).joinToString("\n") { it.name }) },
            confirmButton = {
                TextButton(onClick = {
                    dlg = null
                    d.pane.selected = emptySet()
                    Transfers.delete(d.pane.source, d.list)
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { dlg = null }) { Text("Cancel") } },
        )
        is Dlg.Conflict -> {
            val run = { policy: Policy ->
                dlg = null
                Transfers.transfer(d.src, d.list, d.dst, d.dstDir, d.move, policy)
                if (d.move) Clip.clear()
            }
            AlertDialog(
                onDismissRequest = { dlg = null },
                title = { Text("Name already exists") },
                text = { Text("Some items already exist in the destination folder. What should happen?") },
                confirmButton = {
                    Row {
                        TextButton(onClick = { run(Policy.REPLACE) }) { Text("Replace") }
                        TextButton(onClick = { run(Policy.KEEP_BOTH) }) { Text("Keep both") }
                    }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = { run(Policy.SKIP) }) { Text("Skip") }
                        TextButton(onClick = { dlg = null }) { Text("Cancel") }
                    }
                },
            )
        }
        is Dlg.FileMenu -> {
            val media = sortEntries(d.pane.entries, sortBy).filter { !it.dir && Thumbs.kindOf(it.name) > 0 }
            val mi = media.indexOfFirst { it.path == d.e.path }
            if (mi >= 0) {
                // pictures and videos open straight away: no question first
                LaunchedEffect(d) { dlg = Dlg.Viewer(d.pane.source, media, mi, Thumbs.kindOf(d.e.name) == 2) }
            } else AlertDialog(
                onDismissRequest = { dlg = null },
                title = { Text(d.e.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                text = { Text(fmtSize(d.e.size) + "  " + fmtDate(d.e.mtime)) },
                confirmButton = {
                    Row {
                        TextButton(onClick = {
                            dlg = null
                            openFile(ctx, d.pane.source, d.e)
                        }) { Text("Open") }
                        TextButton(onClick = { dlg = null; d.pane.toggle(d.e.path) }) { Text("Select") }
                    }
                },
                dismissButton = { TextButton(onClick = { dlg = null }) { Text("Close") } },
            )
        }
        is Dlg.Viewer -> MediaViewer(d.src, d.items, d.start, d.full, onChanged = {
            Panes.a.refresh()
            Panes.b.refresh()
        }) { dlg = null }
        is Dlg.Info -> AlertDialog(
            onDismissRequest = { dlg = null },
            title = { Text(d.e.name) },
            text = { Text("${d.src.label}\n${d.e.path}\n${fmtSize(d.e.size)}\n${fmtDate(d.e.mtime)}") },
            confirmButton = { TextButton(onClick = { dlg = null }) { Text("OK") } },
        )
    }
}

@Composable
fun TransferBar() {
    val t by Transfers.state.collectAsState()
    val s = t ?: return
    // a job that ended without problems closes itself; problems and cancellations stay until closed
    LaunchedEffect(s) {
        if (s.finished && !s.cancelled && s.errors.isEmpty()) {
            kotlinx.coroutines.delay(1500)
            if (Transfers.state.value == s) Transfers.dismiss()
        }
    }
    Card(
        Modifier.fillMaxWidth().padding(6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(10.dp)) {
            Text(s.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
            if (!s.finished) {
                Text(s.currentFile, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                if (s.bytesTotal > 0) {
                    val frac = (s.bytesDone.toFloat() / s.bytesTotal).coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
                }
                Text(
                    "${fmtSize(s.bytesDone)} / ${fmtSize(s.bytesTotal)}   ${fmtSize(s.speed)}/s   ${s.filesDone}/${s.filesTotal} files",
                    fontSize = 12.sp,
                )
                TransferCountdown(s)
                TextButton(onClick = { Transfers.cancel() }) { Text("Cancel") }
            } else {
                val skipped = if (s.skipped > 0) ", ${s.skipped} skipped" else ""
                Text(
                    when {
                        s.cancelled -> "Cancelled"
                        s.errors.isEmpty() -> "Done$skipped"
                        else -> "Finished with ${s.errors.size} problem(s)$skipped"
                    },
                    fontSize = 13.sp,
                )
                s.errors.take(3).forEach {
                    Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                val ctx = androidx.compose.ui.platform.LocalContext.current
                Row {
                    TextButton(onClick = { Transfers.dismiss() }) { Text("Close") }
                    if (s.errors.isNotEmpty()) TextButton(onClick = { AppLog.share(ctx) }) { Text("Share log to Elena") }
                }
            }
        }
    }
}

fun toggleFav(p: PaneState, path: String) {
    val src = p.source.id
    if (Favs.isFav(src, path)) {
        Favs.remove(src, path)
        toast("Removed from favourites (the folder is not deleted)")
    } else {
        val name = nameOf(path).ifBlank { p.roots.firstOrNull { it.path == path }?.label ?: path }
        Favs.add(src, path, name)
        toast("Added \"$name\" to favourites")
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PaneView(
    p: PaneState,
    other: PaneState,
    isActive: Boolean,
    sortBy: SortBy,
    onActivate: () -> Unit,
    onDlg: (Dlg) -> Unit,
    modifier: Modifier,
) {
    val peers by Prefs.peers.collectAsState()
    val allFavs by Favs.list.collectAsState()
    val favs = allFavs.filter { it.src == p.source.id }
    val keyUsed by KeyBus.used.collectAsState()
    val listState = rememberLazyListState()
    val sorted = remember(p.entries, sortBy) { sortEntries(p.entries, sortBy) }
    val showCursor = isActive && keyUsed
    // A folder opens at its top; going back returns to where the list was scrolled to.
    LaunchedEffect(p.path, p.source.id) {
        val key = p.source.id + "|" + p.path
        val saved = p.scrollMem[key]
        if (saved != null) {
            listState.scrollToItem(saved.first, saved.second)
        } else {
            val from = p.cameFrom
            val i = if (from != null) sorted.indexOfFirst { it.path == from } else -1
            listState.scrollToItem(if (i > 0) maxOf(0, i - 1) else 0)
        }
        p.cameFrom = null
        androidx.compose.runtime.snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .collect { p.scrollMem[key] = it }
    }
    LaunchedEffect(p.cursor, p.path, showCursor) {
        val count = if (p.path == null) p.roots.size + favs.size else sorted.size
        if (showCursor && count > 0) {
            val idx = p.cursor.coerceIn(0, count - 1)
            // keep the cursor row fully inside the list: scroll when it is hidden or only partly visible
            repeat(3) {
                val info = listState.layoutInfo
                val vis = info.visibleItemsInfo
                val row = vis.firstOrNull { it.index == idx }
                if (row == null) {
                    val first = vis.firstOrNull()?.index ?: 0
                    if (idx < first) listState.animateScrollToItem(idx)
                    else listState.animateScrollToItem(maxOf(0, idx - maxOf(1, vis.size - 2)))
                } else if (row.offset + row.size > info.viewportEndOffset) {
                    listState.animateScrollBy((row.offset + row.size - info.viewportEndOffset).toFloat())
                    return@repeat
                } else if (row.offset < info.viewportStartOffset) {
                    listState.animateScrollBy((row.offset - info.viewportStartOffset).toFloat())
                    return@repeat
                } else return@LaunchedEffect
            }
        }
    }
    var srcMenu by remember { mutableStateOf(false) }
    val clipItems = Clip.items
    val clipSrc = Clip.src
    val borderColor = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline

    Column(modifier.border(if (isActive) 2.dp else 1.dp, borderColor).background(MaterialTheme.colorScheme.surface)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box {
                TextButton(onClick = {
                    onActivate()
                    srcMenu = true
                }) { Text(p.source.label + " v", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                DropdownMenu(expanded = srcMenu, onDismissRequest = { srcMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("This phone") },
                        onClick = {
                            srcMenu = false
                            p.switchTo(LocalSource)
                        },
                    )
                    peers.forEach { pe ->
                        DropdownMenuItem(
                            text = { Text(pe.name) },
                            onClick = {
                                srcMenu = false
                                p.switchTo(RemoteSource(pe.id))
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            if (!Panes.dual) {
                val here = p.path
                val isFav = here != null && allFavs.any { it.src == p.source.id && it.path == here }
                TextButton(onClick = {
                    onActivate()
                    if (here == null) toast("Open a folder first, then tap the star")
                    else toggleFav(p, here)
                }) { PhIcon(R.drawable.ph_star, tint = if (isFav) PhBlue else PhBlue.copy(alpha = 0.45f)) }
            }
            TextButton(onClick = { onActivate(); p.up() }, enabled = p.canGoUp()) { Text("Up") }
            TextButton(onClick = { onActivate(); p.refresh() }) { Text("Refresh") }
            TextButton(onClick = {
                onActivate()
                if (p.path != null) onDlg(Dlg.NewFolder(p)) else toast("Open a folder first")
            }) { Text("New") }
        }
        Text(
            p.path ?: "Choose a storage",
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp),
        )

        val sel = p.entries.filter { it.path in p.selected }
        if (sel.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                val sizeText by produceState("...", p.source, sel.joinToString("|") { it.path }) {
                    value = "..."
                    val src = p.source
                    val items = sel.toList()
                    value = try {
                        withContext(Dispatchers.IO) {
                            var total = 0L
                            var last = 0L
                            fun bump(n: Long) {
                                total += n
                                val t = System.currentTimeMillis()
                                if (t - last > 300) {
                                    last = t
                                    value = fmtSize(total) + " ..."
                                }
                            }
                            fun walk(e: FEntry) {
                                if (!isActive) throw CancellationException()
                                if (!e.dir) {
                                    bump(e.size)
                                    return
                                }
                                val kids = try {
                                    src.list(e.path)
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (ex: Exception) {
                                    emptyList()
                                }
                                for (k in kids) walk(k)
                            }
                            for (e in items) walk(e)
                            fmtSize(total)
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        "?"
                    }
                }
                Text("${sel.size} selected - $sizeText", fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp))
                val shareCtx = androidx.compose.ui.platform.LocalContext.current
                var more by remember { mutableStateOf(false) }
                val hideAct = { onDlg(Dlg.HideChoice(p, sel.filter { it.dir }.map { it.path }, false)) }
                val specialAct = { startSpecialRename(p, sel.filter { it.dir }, null, onDlg) }
                TextButton(onClick = {
                    Clip.set(p.source, sel, false)
                    p.selected = emptySet()
                    toast("Copied ${sel.size} - open a folder and tap Paste")
                }) { Text("Copy") }
                TextButton(onClick = {
                    Clip.set(p.source, sel, true)
                    p.selected = emptySet()
                    toast("Cut ${sel.size} - open a folder and tap Paste")
                }) { Text("Cut") }
                if (sel.size == 1) TextButton(onClick = { onDlg(Dlg.Rename(p, sel[0])) }) { Text("Rename") }
                if (sel.any { it.dir }) TextButton(onClick = specialAct) { Text("Special rename") }
                TextButton(onClick = { onDlg(Dlg.Delete(p, sel)) }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                Box {
                    TextButton(onClick = { more = true }) { Text("More") }
                    androidx.compose.material3.DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                        androidx.compose.material3.DropdownMenuItem(text = { Text("Copy to other pane") }, onClick = { more = false; startTransfer(p.source, sel, other, false, onDlg); p.selected = emptySet() })
                        androidx.compose.material3.DropdownMenuItem(text = { Text("Move to other pane") }, onClick = { more = false; startTransfer(p.source, sel, other, true, onDlg); p.selected = emptySet() })
                        androidx.compose.material3.DropdownMenuItem(text = { Text("Share") }, onClick = { more = false; shareFiles(shareCtx, p.source, sel) })
                        if (sel.any { it.dir }) androidx.compose.material3.DropdownMenuItem(text = { Text("Hide") }, onClick = { more = false; hideAct() })
                        androidx.compose.material3.DropdownMenuItem(text = { Text("Special rename 2 (pick season and episode)") }, onClick = { more = false; onDlg(Dlg.SpecialRename2(p, sel)) })
                        androidx.compose.material3.DropdownMenuItem(text = { Text("Select all") }, onClick = { more = false; p.selected = p.entries.map { it.path }.toSet() })
                        androidx.compose.material3.DropdownMenuItem(text = { Text("Clear selection") }, onClick = { more = false; p.selected = emptySet() })
                    }
                }
            }
        } else if (clipSrc != null && clipItems.isNotEmpty() && p.path != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = {
                        onActivate()
                        startTransfer(clipSrc, clipItems, p, Clip.move, onDlg)
                    },
                    modifier = Modifier.padding(horizontal = 8.dp),
                ) { Text("Paste ${clipItems.size} here (${if (Clip.move) "move" else "copy"})", fontSize = 12.sp) }
                TextButton(onClick = { Clip.clear() }) { Text("Drop") }
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (p.path == null) {
                LazyColumn(Modifier.fillMaxSize(), state = listState) {
                    itemsIndexed(p.roots, key = { _, r -> r.path }) { ri, r ->
                        Row(
                            Modifier.fillMaxWidth()
                                .background(if (showCursor && ri == p.cursor) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else Color.Transparent)
                                .kpNav(
                                    { onActivate(); p.go(r.path) },
                                    claim = showCursor && ri == p.cursor,
                                    onCur = { c -> if (c && KeyBus.toolbar) { KeyBus.toolbar = false; onActivate(); p.cursor = ri } },
                                )
                                .combinedClickableSafe(onLong = { onActivate(); onDlg(Dlg.HideChoice(p, listOf(r.path), true)) }) { onActivate(); p.go(r.path) }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PhIcon(R.drawable.ph_hard_drive)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(r.label, fontWeight = FontWeight.Medium)
                                Text("${fmtSize(r.free)} free of ${fmtSize(r.total)}", fontSize = 12.sp)
                            }
                        }
                    }
                    itemsIndexed(favs, key = { _, f -> "fav:" + f.path }) { fi, f ->
                        val ri = p.roots.size + fi
                        Row(
                            Modifier.fillMaxWidth()
                                .background(if (showCursor && ri == p.cursor) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else Color.Transparent)
                                .kpNav(
                                    { onActivate(); p.goFav(f.path) },
                                    claim = showCursor && ri == p.cursor,
                                    onCur = { c -> if (c && KeyBus.toolbar) { KeyBus.toolbar = false; onActivate(); p.cursor = ri } },
                                )
                                .combinedClickable(onClick = { onActivate(); p.goFav(f.path) }, onLongClick = {
                                    onActivate()
                                    Favs.remove(f.src, f.path)
                                    toast("Removed \"${f.name}\" from favourites (the folder is not deleted)")
                                })
                                .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PhIcon(R.drawable.ph_star)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(f.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(f.path, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = {
                                onActivate()
                                Favs.remove(f.src, f.path)
                                toast("Removed \"${f.name}\" from favourites (the folder is not deleted)")
                            }) { Text("✕") }
                        }
                    }
                }
            } else {
                LazyColumn(Modifier.fillMaxSize(), state = listState) {
                    itemsIndexed(sorted, key = { _, e -> e.path }) { idx, e ->
                        FileRow(
                            src = p.source,
                            e = e,
                            cursor = showCursor && idx == p.cursor,
                            onCursor = { onActivate(); p.cursor = idx },
                            selected = e.path in p.selected,
                            selecting = p.selected.isNotEmpty(),
                            onClick = {
                                onActivate()
                                if (p.selected.isNotEmpty()) p.toggle(e.path)
                                else if (e.dir) p.go(e.path)
                                else onDlg(Dlg.FileMenu(p, e))
                            },
                            onLong = {
                                onActivate()
                                p.toggle(e.path)
                            },
                        )
                    }
                }
            }
            if (p.loading) {
                LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
            }
            val err = p.error
            if (err != null) {
                Column(
                    Modifier.align(Alignment.Center).padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(err, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    TextButton(onClick = { p.refresh() }) { Text("Try again") }
                }
            } else if (!p.loading && p.path != null && sorted.isEmpty()) {
                Text("Empty folder", Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableSafe(onLong: (() -> Unit)? = null, onClick: () -> Unit): Modifier =
    this.combinedClickable(onClick = onClick, onLongClick = onLong)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileRow(src: FileSource, e: FEntry, cursor: Boolean, selected: Boolean, selecting: Boolean, onClick: () -> Unit, onLong: () -> Unit, onCursor: () -> Unit = {}) {
    val bg = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f) else Color.Transparent
    Row(
        Modifier.fillMaxWidth()
            .background(bg)
            .then(if (cursor) Modifier.border(2.dp, MaterialTheme.colorScheme.primary) else Modifier)
            .kpNav(
                onClick,
                shape = RoundedCornerShape(2.dp),
                claim = cursor,
                onCur = { c -> if (c && KeyBus.toolbar) { KeyBus.toolbar = false; onCursor() } },
            )
            .combinedClickable(onClick = onClick, onLongClick = onLong)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting) {
            Checkbox(checked = selected, onCheckedChange = null)
            Spacer(Modifier.width(8.dp))
        }
        val thumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, src.id, e.path, e.mtime) {
            value = Thumbs.load(src, e)
        }
        Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
            val tb = thumb
            if (tb != null) {
                androidx.compose.foundation.Image(
                    bitmap = tb,
                    contentDescription = null,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)),
                )
                if (Thumbs.kindOf(e.name) == 2) {
                    Text("▶", fontSize = 14.sp, color = Color.White, modifier = Modifier.background(Color(0x99000000), RoundedCornerShape(10.dp)).padding(horizontal = 5.dp))
                }
            } else {
                PhIcon(iconFor(e))
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 15.sp)
            Text(
                if (e.dir) fmtDate(e.mtime) else fmtSize(e.size) + "   " + fmtDate(e.mtime),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}


/** Time left for the running job, counting down every second and corrected whenever the speed changes. */
@Composable
fun TransferCountdown(s: TransferState) {
    var ema by remember { mutableStateOf(0.0) }
    var baseSecs by remember { mutableStateOf(-1L) }
    var baseAt by remember { mutableStateOf(System.currentTimeMillis()) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(s.bytesDone, s.speed) {
        if (s.speed > 0) ema = if (ema == 0.0) s.speed.toDouble() else ema * 0.85 + s.speed * 0.15
        baseSecs = if (ema > 0 && s.bytesTotal > s.bytesDone) ((s.bytesTotal - s.bytesDone) / ema).toLong() else -1L
        baseAt = System.currentTimeMillis()
        now = baseAt
    }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(1000)
            now = System.currentTimeMillis()
        }
    }
    val left = if (baseSecs < 0) -1L else maxOf(0L, baseSecs - (now - baseAt) / 1000)
    val txt = if (left < 0) "Calculating time left..." else {
        val h = left / 3600
        val m = (left % 3600) / 60
        val sec = left % 60
        "Time left  " + (if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec))
    }
    Text(txt, fontSize = 13.sp, fontWeight = FontWeight.Medium)
}
