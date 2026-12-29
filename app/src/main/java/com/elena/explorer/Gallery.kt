package com.elena.explorer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A folder the user chose to show as an album, for one source. Kept on this phone only. */
data class Album(val src: String, val path: String, val name: String)

object Albums {
    val list = MutableStateFlow(load())

    private fun load(): List<Album> = try {
        val a = JSONArray(Prefs.albumsJson)
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Album(o.getString("s"), o.getString("p"), o.optString("n", nameOf(o.getString("p"))))
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun persist(l: List<Album>) {
        val a = JSONArray()
        l.forEach { a.put(JSONObject().put("s", it.src).put("p", it.path).put("n", it.name)) }
        Prefs.albumsJson = a.toString()
        list.value = l
    }

    fun forSource(src: String) = list.value.filter { it.src == src }

    @Synchronized
    fun add(src: String, path: String, name: String) {
        if (list.value.any { it.src == src && it.path == path }) return
        persist(list.value + Album(src, path, name.ifBlank { nameOf(path).ifBlank { path } }))
    }

    @Synchronized
    fun remove(src: String, path: String) {
        persist(list.value.filterNot { it.src == src && it.path == path })
    }
}

fun sourceOf(id: String): FileSource = if (id == "local") LocalSource else RemoteSource(id)

private suspend fun mediaIn(src: FileSource, path: String): List<FEntry> = withContext(Dispatchers.IO) {
    try {
        src.list(path).filter { !it.dir && Thumbs.kindOf(it.name) > 0 }.sortedByDescending { it.mtime }
    } catch (e: Exception) {
        emptyList()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GalleryScreen(sourceId: String, initialFolder: Album? = null, onBack: () -> Unit) {
    val src = remember(sourceId) { sourceOf(sourceId) }
    val ctx = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val all by Albums.list.collectAsState()
    val albums = all.filter { it.src == sourceId }
    var open by remember { mutableStateOf<Album?>(initialFolder) }
    var picking by remember { mutableStateOf(false) }
    var viewer by remember { mutableStateOf<Triple<List<FEntry>, Int, Boolean>?>(null) }
    var tick by remember { mutableStateOf(0) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selectMode by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var askDelete by remember { mutableStateOf(false) }

    BackHandler {
        when {
            viewer != null -> viewer = null
            selectMode -> { selectMode = false; selected = emptySet() }
            open != null -> if (initialFolder != null) onBack() else open = null
            else -> onBack()
        }
    }

    val album = open
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                if (selectMode) { selectMode = false; selected = emptySet() }
                else if (album != null && initialFolder == null) open = null else onBack()
            }) { Text("<") }
            Text(
                if (selectMode) "${selected.size} selected" else album?.name ?: "Gallery - ${src.label}",
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (album == null) {
                TextButton(onClick = { picking = true }) { Text("+ Album", fontWeight = FontWeight.Medium) }
            } else {
                if (selectMode && selected.isNotEmpty()) {
                    TextButton(onClick = { askDelete = true }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                } else {
                    TextButton(onClick = { selectMode = !selectMode; selected = emptySet() }) { Text("Select") }
                }
                Box {
                    TextButton(onClick = { menu = true }) { Text("⋮") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Refresh") }, onClick = { menu = false; tick++ })
                        DropdownMenuItem(
                            text = { Text("Remove album from list") },
                            onClick = {
                                menu = false
                                Albums.remove(album.src, album.path)
                                toast("Album removed from the list (the folder and photos are not deleted)")
                                open = null
                            },
                        )
                    }
                }
            }
        }

        if (album == null) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text("My albums", fontSize = 18.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(vertical = 6.dp))
                }
                if (albums.isEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            "No albums yet. Tap \"+ Album\" and choose the folders you want to show as albums on ${src.label}.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                }
                items(albums, key = { it.path }) { a ->
                    val media by produceState<List<FEntry>?>(null, a, tick) { value = mediaIn(src, a.path) }
                    Column(
                        Modifier
                            .kpNav({ open = a; selectMode = false; selected = emptySet() }, shape = RoundedCornerShape(14.dp))
                            .combinedClickable(onClick = { open = a; selectMode = false; selected = emptySet() }, onLongClick = null),
                    ) {
                        Box(
                            Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center,
                        ) {
                            val cover = media?.firstOrNull()
                            if (cover != null) GalThumb(src, cover, Modifier.fillMaxSize()) else PhIcon(R.drawable.ph_images, size = 36.dp)
                        }
                        Text(a.name, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                        Text(
                            media?.size?.toString() ?: "...",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            val media by produceState<List<FEntry>?>(null, album, tick) { value = mediaIn(src, album.path) }
            val list = media
            if (list == null) {
                Text("Loading...", Modifier.padding(16.dp))
            } else if (list.isEmpty()) {
                Text(
                    "No photos or videos here (or the device is not reachable). Tap ⋮ > Refresh to try again.",
                    Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    itemsIndexedGrid(list) { i, e ->
                        val sel = e.path in selected
                        val click = {
                            if (selectMode) selected = if (sel) selected - e.path else selected + e.path
                            else viewer = Triple(list, i, false)
                        }
                        Box(
                            Modifier
                                .aspectRatio(1f)
                                .kpNav(click, shape = RoundedCornerShape(2.dp))
                                .combinedClickable(onClick = click, onLongClick = {
                                    selectMode = true
                                    selected = selected + e.path
                                }),
                        ) {
                            GalThumb(src, e, Modifier.fillMaxSize())
                            if (Thumbs.kindOf(e.name) == 2) {
                                Text(
                                    "▶",
                                    fontSize = 12.sp,
                                    color = Color.White,
                                    modifier = Modifier.align(Alignment.BottomStart).padding(4.dp)
                                        .background(Color(0x99000000), RoundedCornerShape(10.dp)).padding(horizontal = 5.dp),
                                )
                            }
                            if (selectMode) {
                                Box(
                                    Modifier.fillMaxSize().background(if (sel) Color(0x553B82F6) else Color.Transparent),
                                    contentAlignment = Alignment.TopEnd,
                                ) {
                                    Text(if (sel) "✔" else "○", color = Color.White, fontSize = 18.sp, modifier = Modifier.padding(6.dp))
                                }
                            }
                        }
                    }
                }
            }
            if (askDelete) {
                val doomed = (list ?: emptyList()).filter { it.path in selected }
                AlertDialog(
                    onDismissRequest = { askDelete = false },
                    title = { Text("Delete ${doomed.size} item(s)?") },
                    text = { Text("This deletes the real files from ${src.label}. It cannot be undone.") },
                    confirmButton = {
                        TextButton(onClick = {
                            askDelete = false
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    doomed.forEach { try { src.delete(it.path, false) } catch (e: Exception) { } }
                                }
                                selected = emptySet()
                                selectMode = false
                                tick++
                            }
                        }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                    },
                    dismissButton = { TextButton(onClick = { askDelete = false }) { Text("Cancel") } },
                )
            }
        }
    }

    if (picking) {
        FolderPicker(src, onPick = { path, name ->
            picking = false
            Albums.add(sourceId, path, name)
            toast("Album \"$name\" added")
        }, onClose = { picking = false })
    }

    viewer?.let { (items, start, full) ->
        MediaViewer(src, items, start, full, onChanged = { tick++ }) { viewer = null }
    }
}

private inline fun androidx.compose.foundation.lazy.grid.LazyGridScope.itemsIndexedGrid(
    list: List<FEntry>,
    crossinline content: @Composable (Int, FEntry) -> Unit,
) {
    items(list.size, key = { list[it].path }) { i -> content(i, list[i]) }
}

@Composable
private fun GalThumb(src: FileSource, e: FEntry, modifier: Modifier) {
    val thumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, src.id, e.path, e.mtime) {
        value = Thumbs.load(src, e)
    }
    val tb = thumb
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        if (tb != null) {
            androidx.compose.foundation.Image(
                bitmap = tb,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            PhIcon(iconFor(e))
        }
    }
}

/** Small folder chooser used to pick which folders become albums. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FolderPicker(src: FileSource, onPick: (String, String) -> Unit, onClose: () -> Unit, title: String = "Choose a folder for the album") {
    val p = remember(src.id) { PaneState(src).also { it.go(null) } }
    BackHandler { if (p.path != null) p.up() else onClose() }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column {
                Text(p.path ?: "Choose a storage", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.size(4.dp))
                Box(Modifier.fillMaxWidth().size(width = 300.dp, height = 320.dp)) {
                    LazyColumn(Modifier.fillMaxSize()) {
                        if (p.path == null) {
                            itemsIndexed(p.roots, key = { _, r -> r.path }) { _, r ->
                                Row(
                                    Modifier.fillMaxWidth().kpNav({ p.go(r.path) }, shape = RoundedCornerShape(6.dp))
                                        .combinedClickable(onClick = { p.go(r.path) }, onLongClick = null).padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    PhIcon(R.drawable.ph_hard_drive)
                                    Spacer(Modifier.width(10.dp))
                                    Text(r.label)
                                }
                            }
                        } else {
                            val dirs = p.entries.filter { it.dir }.sortedBy { it.name.lowercase() }
                            itemsIndexed(dirs, key = { _, e -> e.path }) { _, e ->
                                Row(
                                    Modifier.fillMaxWidth().kpNav({ p.go(e.path) }, shape = RoundedCornerShape(6.dp))
                                        .combinedClickable(onClick = { p.go(e.path) }, onLongClick = null).padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    PhIcon(R.drawable.ph_folder_open)
                                    Spacer(Modifier.width(10.dp))
                                    Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    p.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { p.up() }, enabled = p.canGoUp()) { Text("Up") }
                TextButton(
                    onClick = { p.path?.let { onPick(it, nameOf(it).ifBlank { it }) } },
                    enabled = p.path != null,
                ) { Text("Use this folder") }
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}
