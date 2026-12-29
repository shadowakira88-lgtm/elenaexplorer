package com.elena.explorer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.Image
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.Dp
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.MimeTypes
import androidx.media3.common.C
import androidx.media3.common.text.CueGroup
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/** True while a video is shown full screen: the screen turns landscape (and in VR mode each eye gets a 16:9 view). */
object VideoFs {
    var on by mutableStateOf(false)
}

/** Full-screen picture / video viewer that floats above the explorer. Left / right arrows go to the next file. */
@Composable
fun MediaViewer(src: FileSource, items: List<FEntry>, start: Int, full: Boolean, onChanged: () -> Unit = {}, onClose: () -> Unit) {
    var list by remember { mutableStateOf(items) }
    var idx by remember { mutableStateOf(start.coerceIn(0, maxOf(0, items.size - 1))) }
    var changed by remember { mutableStateOf(false) }
    var askDelete by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Bitmap?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val close = {
        if (changed) onChanged()
        onClose()
    }
    val e = list[idx.coerceIn(0, list.size - 1)]
    val ctx = LocalContext.current
    val isVideo = Thumbs.kindOf(e.name) == 2
    val zoom = remember(idx) { Zoom() }
    // View = previews only (mode false); Open or tapping a preview = play the video (mode true)
    var mode by remember { mutableStateOf(full) }
    var fs by remember { mutableStateOf(true) }
    var bars by remember(idx) { mutableStateOf(true) }
    var vlcPath by remember { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    val playNow = isVideo && mode
    val vlcOn = vlcPath == e.path
    val barsShown = !(isVideo && playNow && !bars)
    val canSwipe = if (playNow) !fs else if (isVideo) true else zoom.scale <= 1.01f
    val canRef = androidx.compose.runtime.rememberUpdatedState(canSwipe)
    val want = playNow && fs
    LaunchedEffect(want) { VideoFs.on = want }
    DisposableEffect(Unit) { onDispose { VideoFs.on = false } }
    BackHandler { close() }
    LaunchedEffect(idx) {
        delay(250)
        KNav.ensureCurrent()
    }
    Overlay {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(Unit) { detectTapGestures { } }
                .swipeNav({ canRef.value }) { d -> idx = (idx + d).coerceIn(0, list.size - 1) },
        ) {
            AnimatedContent(
                targetState = idx,
                transitionSpec = {
                    val d = tween<androidx.compose.ui.unit.IntOffset>(260)
                    if (targetState > initialState) {
                        (slideInHorizontally(d) { it } + fadeIn(tween(260))) togetherWith (slideOutHorizontally(d) { -it } + fadeOut(tween(260)))
                    } else {
                        (slideInHorizontally(d) { -it } + fadeIn(tween(260))) togetherWith (slideOutHorizontally(d) { it } + fadeOut(tween(260)))
                    }
                },
                label = "media",
            ) { i ->
                val ee = list.getOrNull(i) ?: return@AnimatedContent
                if (Thumbs.kindOf(ee.name) == 2) {
                    key(ee.path, mode) {
                        if (!mode) {
                            PreviewGrid(src, ee) {
                                mode = true
                                fs = true
                            }
                        } else {
                            if (vlcPath == ee.path) VlcPane(src, ee, seek = fs, bars = bars, onBars = { bars = it }, onPrev = if (idx > 0) ({ idx-- }) else null, onNext = if (idx < list.size - 1) ({ idx++ }) else null, onExo = { vlcPath = null }, onOther = { openFile(ctx, src, ee) })
                            else VideoPane(src, ee, seek = fs, onPrev = if (idx > 0) ({ idx-- }) else null, onNext = if (idx < list.size - 1) ({ idx++ }) else null, bars = bars, onBars = { bars = it }, onOther = { openFile(ctx, src, ee) }, onVlc = { vlcPath = ee.path })
                        }
                    }
                } else {
                    val z = remember(i) { if (i == idx) zoom else Zoom() }
                    ImagePane(src, ee, z)
                }
            }

            // top bar
            if (barsShown) Row(
                Modifier.fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent)))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GBtn(Ic.CLOSE, close)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(e.name, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${idx + 1} / ${list.size}", color = Color(0xFFB8C4D6), fontSize = 11.sp)
                }
                if (playNow) {
                    GBtn(if (fs) Ic.WINDOW else Ic.FULL, { fs = !fs })
                    Spacer(Modifier.width(8.dp))
                }
                Box {
                    GBtn(Ic.MORE, { menuOpen = true })
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(text = { Text("Open with another app") }, onClick = { menuOpen = false; openFile(ctx, src, e) })
                        DropdownMenuItem(text = { Text("Share") }, onClick = { menuOpen = false; shareFile(ctx, src, e) })
                        if (!isVideo) DropdownMenuItem(text = { Text("Edit") }, onClick = {
                            menuOpen = false
                            scope.launch {
                                try {
                                    toast("Opening editor...")
                                    val b = loadFull(ctx, src, e)
                                    if (b == null) toast("Cannot edit this picture") else editing = b
                                } catch (ex: kotlinx.coroutines.CancellationException) {
                                    throw ex
                                } catch (ex: Exception) {
                                    toast(ex.message ?: "Cannot edit this picture")
                                }
                            }
                        })
                        DropdownMenuItem(text = { Text("Delete") }, onClick = { menuOpen = false; askDelete = true })
                    }
                }
            }
            // previous / next (not while a picture is zoomed in)
            val arrows = barsShown && !isVideo && zoom.scale <= 1.01f
            if (arrows && idx > 0) Box(Modifier.align(Alignment.CenterStart).padding(6.dp)) { GBtn(Ic.PREV, { idx-- }, 52.dp) }
            if (arrows && idx < list.size - 1) Box(Modifier.align(Alignment.CenterEnd).padding(6.dp)) { GBtn(Ic.NEXT, { idx++ }, 52.dp) }

            if (!isVideo) {
                Row(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    VBtn("−", { zoom.set(zoom.scale / 1.5f) })
                    VBtn("+", { zoom.set(zoom.scale * 1.5f) })
                    if (zoom.scale > 1.01f) {
                        VBtn("▲", { zoom.pan(0f, 1f) })
                        VBtn("▼", { zoom.pan(0f, -1f) })
                        VBtn("◁", { zoom.pan(1f, 0f) })
                        VBtn("▷", { zoom.pan(-1f, 0f) })
                        VBtn("1:1", { zoom.reset() })
                    }
                }
            }
            editing?.let { b ->
                ImageEditor(src, e, b, onClose = { editing = null }, onSaved = { ne ->
                    editing = null
                    changed = true
                    list = list.toMutableList().also { it.add(idx + 1, ne) }
                    idx += 1
                })
            }
        }
    }
    if (askDelete) {
        AlertDialog(
            onDismissRequest = { askDelete = false },
            title = { Text("Delete ${e.name}?") },
            text = { Text("This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    askDelete = false
                    val target = e
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { src.delete(target.path, false) }
                            changed = true
                            toast("Deleted ${target.name}")
                            val nl = list.filter { it.path != target.path }
                            if (nl.isEmpty()) {
                                onChanged()
                                onClose()
                            } else {
                                idx = idx.coerceAtMost(nl.size - 1)
                                list = nl
                            }
                        } catch (ex: kotlinx.coroutines.CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            toast("Cannot delete: " + (ex.message ?: ex.toString()))
                        }
                    }
                }) { Text("Delete", color = androidx.compose.material3.MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { askDelete = false }) { Text("Cancel") } },
        )
    }
}

internal enum class Ic { PLAY, PAUSE, BACK10, FWD10, CLOSE, MORE, FULL, WINDOW, PREV, NEXT }

/** Round glass button with a drawn icon (no emoji glyphs). */
@Composable
internal fun GBtn(ic: Ic, onClick: () -> Unit, size: Dp = 46.dp) {
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(0x66000000))
            .border(0.5.dp, Color(0x40FFFFFF), CircleShape)
            .kpNav(onClick, shape = CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(size * 0.46f)) { drawIc(ic) }
        if (ic == Ic.BACK10 || ic == Ic.FWD10) Text("10", color = Color.White, fontSize = (size.value * 0.19f).sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
    }
}

private fun DrawScope.drawIc(ic: Ic) {
    val w = size.width
    val white = Color.White
    val sw = w * 0.1f
    val st = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
    when (ic) {
        Ic.PLAY -> {
            val pth = Path().apply {
                moveTo(w * 0.26f, w * 0.12f); lineTo(w * 0.92f, w * 0.5f); lineTo(w * 0.26f, w * 0.88f); close()
            }
            drawPath(pth, white)
            drawPath(pth, white, style = Stroke(w * 0.14f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        Ic.PAUSE -> {
            val r = androidx.compose.ui.geometry.CornerRadius(w * 0.07f)
            drawRoundRect(white, Offset(w * 0.17f, w * 0.1f), Size(w * 0.24f, w * 0.8f), r)
            drawRoundRect(white, Offset(w * 0.59f, w * 0.1f), Size(w * 0.24f, w * 0.8f), r)
        }
        Ic.FWD10, Ic.BACK10 -> {
            val flip = ic == Ic.BACK10
            scale(if (flip) -1f else 1f, 1f) {
                val c = Offset(w / 2f, w / 2f)
                val rad = w * 0.44f
                drawArc(white, -60f, 300f, false, Offset(c.x - rad, c.y - rad), Size(rad * 2, rad * 2), style = st)
                val th = Math.toRadians(240.0)
                val px = c.x + rad * Math.cos(th).toFloat()
                val py = c.y + rad * Math.sin(th).toFloat()
                // direction of travel (clockwise) at the end of the arc
                val tx = (-Math.sin(th)).toFloat()
                val ty = Math.cos(th).toFloat()
                val len = w * 0.3f
                for (a in doubleArrayOf(0.55, -0.55)) {
                    val bx = -tx * Math.cos(a).toFloat() + ty * Math.sin(a).toFloat()
                    val by = -ty * Math.cos(a).toFloat() - tx * Math.sin(a).toFloat()
                    drawLine(white, Offset(px, py), Offset(px + bx * len, py + by * len), sw, StrokeCap.Round)
                }
            }
        }
        Ic.CLOSE -> {
            drawLine(white, Offset(w * 0.16f, w * 0.16f), Offset(w * 0.84f, w * 0.84f), sw, StrokeCap.Round)
            drawLine(white, Offset(w * 0.84f, w * 0.16f), Offset(w * 0.16f, w * 0.84f), sw, StrokeCap.Round)
        }
        Ic.MORE -> for (i in 0..2) drawCircle(white, w * 0.085f, Offset(w / 2f, w * (0.2f + 0.3f * i)))
        Ic.FULL, Ic.WINDOW -> {
            val a = w * 0.1f
            val b = w * 0.36f
            val inward = ic == Ic.WINDOW
            fun corner(x: Float, y: Float, dx: Float, dy: Float) {
                // an L shaped bracket in one corner; for WINDOW the brackets sit closer to the middle
                val ox = if (inward) dx * (w * 0.2f) else 0f
                val oy = if (inward) dy * (w * 0.2f) else 0f
                val cx = x + ox
                val cy = y + oy
                drawLine(white, Offset(cx, cy), Offset(cx + dx * -(b - a), cy), sw, StrokeCap.Round)
                drawLine(white, Offset(cx, cy), Offset(cx, cy + dy * -(b - a)), sw, StrokeCap.Round)
            }
            corner(w - a, w - a, 1f, 1f)
            corner(a, w - a, -1f, 1f)
            corner(a, a, -1f, -1f)
            corner(w - a, a, 1f, -1f)
        }
        Ic.PREV -> {
            val pth = Path().apply { moveTo(w * 0.65f, w * 0.14f); lineTo(w * 0.3f, w * 0.5f); lineTo(w * 0.65f, w * 0.86f) }
            drawPath(pth, white, style = st)
        }
        Ic.NEXT -> {
            val pth = Path().apply { moveTo(w * 0.35f, w * 0.14f); lineTo(w * 0.7f, w * 0.5f); lineTo(w * 0.35f, w * 0.86f) }
            drawPath(pth, white, style = st)
        }
    }
}

@Composable
internal fun VBtn(label: String, onClick: () -> Unit, big: Boolean = false, icon: Int? = null) {
    Box(
        Modifier
            .size(if (big) 54.dp else 44.dp)
            .clip(CircleShape)
            .background(Color(0x99000000))
            .kpNav(onClick, shape = CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) PhIcon(icon) else Text(label, color = Color.White, fontSize = if (big) 22.sp else 18.sp)
    }
}

private class Zoom {
    var scale by mutableFloatStateOf(1f)
    var ox by mutableFloatStateOf(0f)
    var oy by mutableFloatStateOf(0f)
    var box by mutableStateOf(IntSize.Zero)

    fun clampOffset() {
        val mx = box.width * (scale - 1f) / 2f
        val my = box.height * (scale - 1f) / 2f
        ox = ox.coerceIn(-mx, mx)
        oy = oy.coerceIn(-my, my)
    }

    fun set(s: Float) {
        scale = s.coerceIn(1f, 8f)
        if (scale <= 1.01f) {
            scale = 1f
            ox = 0f
            oy = 0f
        }
        clampOffset()
    }

    fun pan(dx: Float, dy: Float) {
        ox += dx * box.width * 0.2f
        oy += dy * box.height * 0.2f
        clampOffset()
    }

    fun reset() {
        scale = 1f
        ox = 0f
        oy = 0f
    }
}

@Composable
private fun ImagePane(src: FileSource, e: FEntry, z: Zoom) {
    val ctx = LocalContext.current
    var err by remember(e.path) { mutableStateOf<String?>(null) }
    val bmp by produceState<Bitmap?>(null, e.path) {
        try {
            value = loadFull(ctx, src, e) ?: run { err = "Cannot show this image"; null }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (ex: Exception) {
            err = ex.message ?: "Cannot load this image"
        }
    }
    val b = bmp
    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { z.box = it }
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, gz, _ ->
                    z.scale = (z.scale * gz).coerceIn(1f, 8f)
                    if (z.scale > 1f) {
                        z.ox += pan.x
                        z.oy += pan.y
                    } else {
                        z.ox = 0f
                        z.oy = 0f
                    }
                    z.clampOffset()
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { if (z.scale > 1.01f) z.reset() else z.set(3f) })
            },
        contentAlignment = Alignment.Center,
    ) {
        if (b == null) {
            Text(err ?: "Loading...", color = Color(0xFFB8C4D6))
        } else {
            Image(
                bitmap = b.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(scaleX = z.scale, scaleY = z.scale, translationX = z.ox, translationY = z.oy),
            )
        }
    }
}

private suspend fun loadFull(ctx: android.content.Context, src: FileSource, e: FEntry): Bitmap? = withContext(Dispatchers.IO) {
    val f: File = if (e.path.startsWith("content://")) {
        val out = File(ctx.cacheDir, "view").also { it.mkdirs() }.let { File(it, "c" + e.path.hashCode()) }
        ctx.contentResolver.openInputStream(Uri.parse(e.path))?.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
        out
    } else if (src.id == "local") {
        File(e.path)
    } else {
        val dir = File(ctx.cacheDir, "view")
        dir.mkdirs()
        val out = File(dir, "v" + e.path.hashCode() + "_" + e.mtime)
        if (!out.exists() || out.length() != e.size) {
            dir.listFiles()?.forEach { if (it.name != out.name && it.lastModified() < System.currentTimeMillis() - 600_000) it.delete() }
            val tmp = File(dir, out.name + ".part")
            try {
                src.openRead(e.path).use { i ->
                    tmp.outputStream().use { o ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            ensureActive()
                            val n = i.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                        }
                    }
                }
                tmp.renameTo(out)
            } catch (ex: Throwable) {
                tmp.delete()
                throw ex
            }
        }
        out
    }
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(f.path, o)
    if (o.outWidth <= 0) return@withContext null
    var s = 1
    while (o.outWidth / (s * 2) >= 2400 || o.outHeight / (s * 2) >= 2400) s *= 2
    var bm = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s }) ?: return@withContext null
    val rot = try {
        when (ExifInterface(f.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
            6 -> 90f
            3 -> 180f
            8 -> 270f
            else -> 0f
        }
    } catch (ex: Exception) {
        0f
    }
    if (rot != 0f) bm = Bitmap.createBitmap(bm, 0, 0, bm.width, bm.height, Matrix().apply { postRotate(rot) }, true)
    bm
}

private fun fmtTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val ss = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, ss) else "%d:%02d".format(m, ss)
}

private val SUB_EXT = setOf("srt", "vtt", "ass", "ssa")

private fun subMime(n: String) = when (n.substringAfterLast('.').lowercase()) {
    "vtt" -> MimeTypes.TEXT_VTT
    "ass", "ssa" -> MimeTypes.TEXT_SSA
    else -> MimeTypes.APPLICATION_SUBRIP
}

/** Subtitle files that sit in the same folder as the video. */
internal suspend fun folderSubs(src: FileSource, e: FEntry): List<FEntry> = withContext(Dispatchers.IO) {
    try {
        val dir = e.path.substringBeforeLast('/', "")
        src.list(if (dir.isEmpty()) "/" else dir)
            .filter { !it.dir && it.name.substringAfterLast('.', "").lowercase() in SUB_EXT }
            .sortedBy { it.name.lowercase() }
    } catch (ex: kotlinx.coroutines.CancellationException) {
        throw ex
    } catch (ex: Exception) {
        emptyList()
    }
}

/** A subtitle with the same name as the video: "Film.srt", "Film.eng.srt", "Film.eng.1.srt". */
internal fun sameName(v: FEntry, s: FEntry): Boolean {
    val b = v.name.substringBeforeLast('.').lowercase()
    val n = s.name.substringBeforeLast('.').lowercase()
    return n == b || n.startsWith("$b.")
}

internal suspend fun subConfig(ctx: android.content.Context, src: FileSource, v: FEntry, s: FEntry, pick: Boolean): MediaItem.SubtitleConfiguration =
    withContext(Dispatchers.IO) {
        val ext = s.name.substringAfterLast('.', "srt").lowercase()
        val uri = if (src.id == "local") Uri.fromFile(File(s.path)) else {
            val dir = File(ctx.cacheDir, "subs").also { it.mkdirs() }
            val f = File(dir, "s" + s.path.hashCode() + "_" + s.mtime + "." + ext)
            if (!f.exists() || f.length() != s.size) src.openRead(s.path).use { i -> f.outputStream().use { o -> i.copyTo(o) } }
            Uri.fromFile(f)
        }
        val b = v.name.substringBeforeLast('.')
        val rest = s.name.substringBeforeLast('.').let { if (it.length > b.length) it.substring(b.length).trim('.', ' ', '_', '-') else "" }
        MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(subMime(s.name))
            .setLabel(if (rest.isNotEmpty()) rest else s.name)
            .setLanguage(rest.substringBefore('.').takeIf { it.length in 2..3 })
            .setSelectionFlags(if (pick) C.SELECTION_FLAG_DEFAULT else 0)
            .build()
    }

@Composable
private fun VideoPane(src: FileSource, e: FEntry, seek: Boolean, onPrev: (() -> Unit)?, onNext: (() -> Unit)?, bars: Boolean, onBars: (Boolean) -> Unit, onOther: () -> Unit, onVlc: () -> Unit) {
    val ctx = LocalContext.current
    var error by remember(e.path) { mutableStateOf<String?>(null) }
    var subCfg by remember(e.path) { mutableStateOf(listOf<MediaItem.SubtitleConfiguration>()) }
    var baseUri by remember(e.path) { mutableStateOf<Uri?>(null) }
    var folderList by remember(e.path) { mutableStateOf(listOf<FEntry>()) }
    var cueText by remember(e.path) { mutableStateOf("") }
    var audioDlg by remember(e.path) { mutableStateOf(false) }
    var subDlg by remember(e.path) { mutableStateOf(0) } // 0 closed, 1 tracks, 2 files in the folder
    val vscope = androidx.compose.runtime.rememberCoroutineScope()
    val player by produceState<ExoPlayer?>(null, e.path) {
        var made: ExoPlayer? = null
        try {
            // Same engine as ElenaKodi: ExoPlayer + FFmpeg audio decoders (AC3, E-AC3, DTS, TrueHD ...).
            val rf = DefaultRenderersFactory(ctx)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                .setEnableDecoderFallback(true)
            val uri: Uri
            val factory: DefaultMediaSourceFactory
            if (src is RemoteSource) {
                val u = withContext(Dispatchers.IO) { src.mediaUrl(e.path) }
                uri = Uri.parse(u)
                val ok = OkHttpDataSource.Factory(src.httpClient()).setDefaultRequestProperties(mapOf("X-Token" to src.tokenValue()))
                factory = DefaultMediaSourceFactory(DefaultDataSource.Factory(ctx, ok))
            } else if (e.path.startsWith("http://") || e.path.startsWith("https://") || e.path.startsWith("content://")) {
                uri = Uri.parse(e.path)
                factory = DefaultMediaSourceFactory(ctx)
            } else {
                uri = Uri.fromFile(File(e.path))
                factory = DefaultMediaSourceFactory(ctx)
            }
            val lc = DefaultLoadControl.Builder()
                .setBufferDurationsMs(30_000, 90_000, 1_500, 4_000)
                .setTargetBufferBytes(48 * 1024 * 1024)
                .build()
            val p = ExoPlayer.Builder(ctx, rf).setMediaSourceFactory(factory).setLoadControl(lc).build()
            made = p
            baseUri = uri
            // subtitles with the same name as the video are loaded by themselves
            val all = folderSubs(src, e)
            folderList = all
            val auto = all.filter { sameName(e, it) }
            val cfgs = ArrayList<MediaItem.SubtitleConfiguration>()
            for ((i, a) in auto.withIndex()) {
                try { cfgs.add(subConfig(ctx, src, e, a, i == 0)) } catch (ex: kotlinx.coroutines.CancellationException) { throw ex } catch (ex: Exception) { }
            }
            subCfg = cfgs
            p.setMediaItem(MediaItem.Builder().setUri(uri).setSubtitleConfigurations(cfgs).build(), Cast.takeStart(e.path))
            p.prepare()
            p.playWhenReady = true
            value = p
        } catch (ex: Throwable) {
            error = ex.message ?: "Cannot play this video"
        }
        awaitDispose { made?.release() }
    }
    val p = player
    var playing by remember(p) { mutableStateOf(true) }
    var pos by remember(p) { mutableStateOf(0L) }
    var dur by remember(p) { mutableStateOf(0L) }
    var ratio by remember(p) { mutableFloatStateOf(16f / 9f) }
    var buffering by remember(p) { mutableStateOf(true) }
    var barW by remember { mutableStateOf(1) }
    var swipe by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(p) {
        val pl = p ?: return@LaunchedEffect
        pl.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_ENDED) playing = false
            }

            override fun onVideoSizeChanged(v: VideoSize) {
                if (v.width > 0 && v.height > 0) ratio = v.width * v.pixelWidthHeightRatio / v.height
            }

            override fun onCues(c: CueGroup) {
                cueText = c.cues.mapNotNull { it.text?.toString() }.joinToString("\n")
            }

            override fun onPlayerError(er: PlaybackException) {
                val net = er.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                    er.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                if (!net) {
                    toast("Switching to VLC engine…")
                    onVlc()
                } else error = "Cannot play this video (${er.errorCodeName})"
            }
        })
        while (true) {
            pos = pl.currentPosition
            dur = pl.duration.takeIf { it > 0 } ?: 0L
            delay(300)
        }
    }

    var tick by remember { mutableStateOf(0) }
    val navCur = KNav.current
    LaunchedEffect(navCur) { tick++ }
    LaunchedEffect(bars, playing, tick, subDlg, audioDlg) {
        if (bars && playing && subDlg == 0 && !audioDlg) {
            delay(if (KNav.active) 7000 else 3500)
            onBars(false)
        }
    }
    val barsRef by androidx.compose.runtime.rememberUpdatedState(bars)
    val onBarsRef by androidx.compose.runtime.rememberUpdatedState(onBars)
    fun touch(f: () -> Unit): () -> Unit = { tick++; f() }
    fun skip(ms: Long) {
        p?.let { it.seekTo((it.currentPosition + ms).coerceIn(0L, if (it.duration > 0) it.duration else Long.MAX_VALUE)) }
    }
    fun toggle() {
        p?.let { if (it.isPlaying) it.pause() else { if (it.playbackState == Player.STATE_ENDED) it.seekTo(0); it.play() } }
    }

    Box(
        Modifier.fillMaxSize().pointerInput(p) {
            detectTapGestures(
                onTap = { onBarsRef(!barsRef) },
                onDoubleTap = { o ->
                    tick++
                    when {
                        o.x < size.width / 3f -> skip(-10_000)
                        o.x > size.width * 2f / 3f -> skip(10_000)
                        else -> toggle()
                    }
                },
            )
        }.pointerInput(p, seek) {
            if (!seek) return@pointerInput
            var total = 0f
            var base = 0L
            detectHorizontalDragGestures(
                onDragStart = {
                    total = 0f
                    base = p?.currentPosition ?: 0L
                },
                onDragEnd = { swipe = null },
                onDragCancel = { swipe = null },
            ) { _, dx ->
                total += dx
                val pl = p ?: return@detectHorizontalDragGestures
                // a swipe across the whole width = 2 minutes
                val delta = (total / size.width * 120_000f).toLong()
                val target = (base + delta).coerceIn(0L, if (pl.duration > 0) pl.duration else Long.MAX_VALUE)
                pl.seekTo(target)
                swipe = (if (delta >= 0) "+" else "-") + fmtTime(Math.abs(delta)) + "  >  " + fmtTime(target)
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        if (p != null) {
            AndroidView(
                factory = { c -> TextureView(c).also { p.setVideoTextureView(it) } },
                modifier = Modifier.aspectRatio(ratio),
            )
        }
        if (cueText.isNotEmpty()) {
            Text(
                cueText, color = Color.White, fontSize = 16.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 24.dp).padding(bottom = if (bars) 130.dp else 28.dp)
                    .background(Color(0x99000000), androidx.compose.foundation.shape.RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
        // with the controls hidden, any keypad key shows them again (Left / Right also skip, OK pauses)
        if (!bars) Box(
            Modifier.fillMaxSize().kpNav(
                { tick++; onBars(true); toggle() },
                shape = androidx.compose.foundation.shape.RoundedCornerShape(0.dp),
                onDir = { d ->
                    tick++
                    onBars(true)
                    if (d == 2) skip(-10_000) else if (d == 3) skip(10_000)
                    true
                },
                onCur = { if (it) onBars(true) },
            ),
        )
        swipe?.let { Text(it, color = Color.White, fontSize = 22.sp, modifier = Modifier.background(Color(0x99000000), androidx.compose.foundation.shape.RoundedCornerShape(10.dp)).padding(12.dp)) }
        val er = error
        if (er != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                Text(er, color = Color.White, fontSize = 14.sp)
                Box(Modifier.padding(top = 12.dp)) { TextButton(onClick = onOther) { Text("Open with another app") } }
            }
        } else if (buffering) {
            Text("Loading...", color = Color(0xFFB8C4D6))
        }

        if (bars && er == null) {
            // centre: back 10 s, play / pause, forward 10 s
            Row(
                Modifier.align(Alignment.Center),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onPrev != null) GBtn(Ic.PREV, touch { onPrev() }, 42.dp) else Spacer(Modifier.size(42.dp))
                GBtn(Ic.BACK10, touch { skip(-10_000) }, 56.dp)
                GBtn(if (playing) Ic.PAUSE else Ic.PLAY, touch { toggle() }, 80.dp)
                GBtn(Ic.FWD10, touch { skip(10_000) }, 56.dp)
                if (onNext != null) GBtn(Ic.NEXT, touch { onNext() }, 42.dp) else Spacer(Modifier.size(42.dp))
            }
            // bottom: seek bar, times, audio and engine
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .size(30.dp)
                        .onSizeChanged { barW = maxOf(1, it.width) }
                        .kpNav(
                            touch { toggle() },
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                            onDir = { d ->
                                if (d == 2 || d == 3) {
                                    tick++
                                    skip(if (d == 2) -10_000L else 10_000L)
                                    true
                                } else false
                            },
                        )
                        .pointerInput(p) {
                            detectTapGestures { o -> tick++; p?.let { pl -> if (pl.duration > 0) pl.seekTo((pl.duration * (o.x / size.width)).toLong()) } }
                        }
                        .pointerInput(p) {
                            detectHorizontalDragGestures { ch, _ ->
                                tick++
                                p?.let { pl -> if (pl.duration > 0) pl.seekTo((pl.duration * (ch.position.x / size.width).coerceIn(0f, 1f)).toLong()) }
                            }
                        }
                        .drawBehind {
                            val h = 4.dp.toPx()
                            val y = (size.height - h) / 2f
                            drawRect(Color(0x44FFFFFF), Offset(0f, y), Size(size.width, h))
                            val f = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
                            drawRect(PhGreen, Offset(0f, y), Size(size.width * f, h))
                            drawCircle(Color.White, 7.dp.toPx(), Offset(size.width * f, size.height / 2f))
                        },
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(fmtTime(pos), color = Color.White, fontSize = 12.sp)
                    Spacer(Modifier.weight(1f))
                    Text(fmtTime(dur), color = Color(0xFFB8C4D6), fontSize = 12.sp)
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Chip("Audio", touch { audioDlg = true }, Modifier.weight(1f))
                    Chip("Subtitles", touch { subDlg = 1 }, Modifier.weight(1f))
                    Chip("VLC", touch { onVlc() }, Modifier.weight(1f))
                }
            }
        }
    }

    if (audioDlg) {
        val pl = p
        val aud = ArrayList<Pair<androidx.media3.common.Tracks.Group, Int>>()
        if (pl != null) for (g in pl.currentTracks.groups) if (g.type == C.TRACK_TYPE_AUDIO) for (i in 0 until g.length) aud.add(g to i)
        PickDialog(
            "Audio track",
            aud.mapIndexed { n, (g, i) ->
                val f = g.getTrackFormat(i)
                ((f.label ?: f.language ?: "Track ${n + 1}") + (if (f.channelCount > 0) " · ${f.channelCount} ch" else "")) to g.isTrackSelected(i)
            },
            "No audio track information for this video",
            onPick = { n ->
                val (g, i) = aud[n]
                pl?.let { it.trackSelectionParameters = it.trackSelectionParameters.buildUpon().setOverrideForType(androidx.media3.common.TrackSelectionOverride(g.mediaTrackGroup, i)).build() }
                audioDlg = false
                toast("Audio track ${n + 1}/${aud.size}")
            },
            onClose = { audioDlg = false },
        )
    }

    if (subDlg != 0) {
        val pl = p
        if (subDlg == 1) {
            val texts = ArrayList<Pair<androidx.media3.common.Tracks.Group, Int>>()
            if (pl != null) for (g in pl.currentTracks.groups) if (g.type == C.TRACK_TYPE_TEXT) for (i in 0 until g.length) texts.add(g to i)
            val off = pl?.trackSelectionParameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true
            AlertDialog(
                onDismissRequest = { subDlg = 0 },
                title = { Text("Subtitles") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        TextButton(onClick = {
                            pl?.let { it.trackSelectionParameters = it.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build() }
                            subDlg = 0
                            toast("Subtitles off")
                        }, Modifier.fillMaxWidth()) { Text((if (off) "✓ " else "") + "Off", Modifier.fillMaxWidth()) }
                        texts.forEachIndexed { n, (g, i) ->
                            val f = g.getTrackFormat(i)
                            val name = f.label ?: f.language ?: ("Track " + (n + 1))
                            val sel = !off && g.isTrackSelected(i)
                            TextButton(onClick = {
                                pl?.let {
                                    it.trackSelectionParameters = it.trackSelectionParameters.buildUpon()
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                        .setOverrideForType(androidx.media3.common.TrackSelectionOverride(g.mediaTrackGroup, i)).build()
                                }
                                subDlg = 0
                                toast("Subtitles: $name")
                            }, Modifier.fillMaxWidth()) { Text((if (sel) "✓ " else "") + name, Modifier.fillMaxWidth(), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                        if (texts.isEmpty()) Text("No subtitles found with this video", fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                        TextButton(onClick = { subDlg = 2 }, Modifier.fillMaxWidth()) { Text("Add a subtitle file from this folder...", Modifier.fillMaxWidth()) }
                    }
                },
                confirmButton = { TextButton(onClick = { subDlg = 0 }) { Text("Close") } },
            )
        } else {
            AlertDialog(
                onDismissRequest = { subDlg = 1 },
                title = { Text("Subtitle files in this folder") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (folderList.isEmpty()) Text("No .srt, .vtt or .ass files here", fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                        folderList.forEach { f ->
                            TextButton(onClick = {
                                subDlg = 0
                                vscope.launch {
                                    try {
                                        val c = subConfig(ctx, src, e, f, true)
                                        val all = subCfg.map { it.buildUpon().setSelectionFlags(0).build() } + c
                                        subCfg = all
                                        val pl2 = p
                                        val u = baseUri
                                        if (pl2 != null && u != null) {
                                            val at = pl2.currentPosition
                                            val was = pl2.playWhenReady
                                            pl2.trackSelectionParameters = pl2.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
                                            pl2.setMediaItem(MediaItem.Builder().setUri(u).setSubtitleConfigurations(all).build(), at)
                                            pl2.prepare()
                                            pl2.playWhenReady = was
                                            toast("Subtitles: " + f.name)
                                        }
                                    } catch (ex: kotlinx.coroutines.CancellationException) {
                                        throw ex
                                    } catch (ex: Exception) {
                                        toast("Cannot load this subtitle: " + (ex.message ?: ""))
                                    }
                                }
                            }, Modifier.fillMaxWidth()) { Text(f.name, Modifier.fillMaxWidth(), maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { subDlg = 1 }) { Text("Back") } },
            )
        }
    }
}

/** A short list to pick from; the current one is ticked. */
@Composable
internal fun PickDialog(title: String, rows: List<Pair<String, Boolean>>, empty: String, onPick: (Int) -> Unit, onClose: () -> Unit, extra: (@Composable () -> Unit)? = null) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (rows.isEmpty()) Text(empty, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                rows.forEachIndexed { n, (name, sel) ->
                    TextButton(onClick = { onPick(n) }, Modifier.fillMaxWidth()) {
                        Text((if (sel) "✓ " else "") + name, Modifier.fillMaxWidth(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                extra?.invoke()
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

/** The on-screen controls (centre buttons, seek bar, times and a row of chips) shared by the VLC engine. */
@Composable
internal fun BoxScope.PlayerControls(
    playing: Boolean, pos: Long, dur: Long,
    onToggle: () -> Unit, onSkip: (Long) -> Unit, onSeekFrac: (Float) -> Unit,
    onPrev: (() -> Unit)?, onNext: (() -> Unit)?, touched: () -> Unit,
    chips: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    fun t(f: () -> Unit): () -> Unit = { touched(); f() }
    Row(
        Modifier.align(Alignment.Center),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onPrev != null) GBtn(Ic.PREV, t { onPrev() }, 42.dp) else Spacer(Modifier.size(42.dp))
        GBtn(Ic.BACK10, t { onSkip(-10_000) }, 56.dp)
        GBtn(if (playing) Ic.PAUSE else Ic.PLAY, t { onToggle() }, 80.dp)
        GBtn(Ic.FWD10, t { onSkip(10_000) }, 56.dp)
        if (onNext != null) GBtn(Ic.NEXT, t { onNext() }, 42.dp) else Spacer(Modifier.size(42.dp))
    }
    Column(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .size(30.dp)
                .kpNav(
                    t { onToggle() },
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                    onDir = { d ->
                        if (d == 2 || d == 3) {
                            touched()
                            onSkip(if (d == 2) -10_000L else 10_000L)
                            true
                        } else false
                    },
                )
                .pointerInput(Unit) {
                    detectTapGestures { o -> touched(); onSeekFrac(o.x / size.width) }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures { ch, _ -> touched(); onSeekFrac((ch.position.x / size.width).coerceIn(0f, 1f)) }
                }
                .drawBehind {
                    val h = 4.dp.toPx()
                    val y = (size.height - h) / 2f
                    drawRect(Color(0x44FFFFFF), Offset(0f, y), Size(size.width, h))
                    val f = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
                    drawRect(PhGreen, Offset(0f, y), Size(size.width * f, h))
                    drawCircle(Color.White, 7.dp.toPx(), Offset(size.width * f, size.height / 2f))
                },
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(fmtTime(pos), color = Color.White, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Text(fmtTime(dur), color = Color(0xFFB8C4D6), fontSize = 12.sp)
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = chips,
        )
    }
}

@Composable
internal fun Chip(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp)
    Box(
        modifier
            .clip(shape)
            .background(Color(0x66000000))
            .border(0.5.dp, Color(0x55FFFFFF), shape)
            .kpNav(onClick, shape = shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Color.White, fontSize = 13.sp, maxLines = 1, softWrap = false) }
}

/** Slide left / right with one finger = next / previous file. It only watches the touch, so other gestures keep working. */
private fun Modifier.swipeNav(enabled: () -> Boolean, onSwipe: (Int) -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var multi = !enabled()
        var last = down.position
        while (true) {
            val ev = awaitPointerEvent()
            if (ev.changes.count { it.pressed } > 1 || !enabled()) multi = true
            val c = ev.changes.firstOrNull() ?: break
            last = c.position
            if (!c.pressed) break
        }
        val dx = last.x - down.position.x
        val dy = last.y - down.position.y
        if (enabled() && !multi && Math.abs(dx) > 120f && Math.abs(dx) > Math.abs(dy) * 1.5f) onSwipe(if (dx < 0) 1 else -1)
    }
}

/**
 * View mode for a video: ONE landscape box (the phone stays portrait). The video is split into 6 equal parts and the
 * first 2 seconds of each part are shown in turn in that same box (a 60 minute video: 0, 10, 20, 30, 40, 50 minutes).
 * Tap the box to play the video; tap a time under it to jump to that part.
 */
@Composable
private fun PreviewGrid(src: FileSource, e: FEntry, onOpen: () -> Unit) {
    val n = 6
    val ctx = LocalContext.current
    var active by remember(e.path) { mutableStateOf(0) }
    var startAt by remember(e.path) { mutableStateOf(0) }
    var durMs by remember(e.path) { mutableStateOf(0L) }
    var ready by remember(e.path) { mutableStateOf(false) }
    var ratio by remember(e.path) { mutableFloatStateOf(16f / 9f) }
    val player by produceState<ExoPlayer?>(null, e.path) {
        var made: ExoPlayer? = null
        try {
            val rf = DefaultRenderersFactory(ctx).setEnableDecoderFallback(true)
            val uri: Uri
            val factory: DefaultMediaSourceFactory
            if (src is RemoteSource) {
                val u = withContext(Dispatchers.IO) { src.mediaUrl(e.path) }
                uri = Uri.parse(u)
                val ok = OkHttpDataSource.Factory(src.httpClient()).setDefaultRequestProperties(mapOf("X-Token" to src.tokenValue()))
                factory = DefaultMediaSourceFactory(DefaultDataSource.Factory(ctx, ok))
            } else {
                uri = Uri.fromFile(File(e.path))
                factory = DefaultMediaSourceFactory(ctx)
            }
            val lc = DefaultLoadControl.Builder().setBufferDurationsMs(3_000, 8_000, 500, 1_500).setTargetBufferBytes(8 * 1024 * 1024).build()
            val p = ExoPlayer.Builder(ctx, rf).setMediaSourceFactory(factory).setLoadControl(lc).build()
            made = p
            p.volume = 0f
            p.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    ready = true
                }

                override fun onVideoSizeChanged(v: VideoSize) {
                    if (v.width > 0 && v.height > 0) ratio = v.width * v.pixelWidthHeightRatio / v.height
                }
            })
            p.setMediaItem(MediaItem.fromUri(uri))
            p.prepare()
            value = p
        } catch (ex: kotlinx.coroutines.CancellationException) {
            throw ex
        } catch (ex: Throwable) {
        }
        awaitDispose { made?.release() }
    }
    LaunchedEffect(player, startAt) {
        val p = player ?: return@LaunchedEffect
        var d = durMs
        var guard = 0
        while (d <= 0L && guard < 300) {
            delay(200)
            d = p.duration.takeIf { it > 0 } ?: 0L
            guard++
        }
        if (d <= 0L) return@LaunchedEffect
        durMs = d
        var i = startAt
        while (true) {
            active = i
            val start = d * i / n
            p.seekTo(start)
            p.play()
            var t = 0
            while (t < 80 && !(p.playbackState == Player.STATE_READY && p.currentPosition >= start + 200)) {
                delay(100)
                t++
            }
            t = 0
            while (t < 30 && p.currentPosition < start + 2000) {
                delay(100)
                t++
            }
            i = (i + 1) % n
        }
    }
    Column(
        Modifier.fillMaxSize().padding(top = 72.dp, start = 10.dp, end = 10.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        val shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp)
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(shape)
                .background(Color(0xFF101820))
                .kpNav(onOpen, shape = shape)
                .clickable(onClick = onOpen),
            contentAlignment = Alignment.Center,
        ) {
            val p = player
            if (p != null) {
                val fit = if (ratio > 16f / 9f) Modifier.fillMaxWidth().aspectRatio(ratio) else Modifier.fillMaxHeight().aspectRatio(ratio)
                AndroidView(
                    factory = { c -> TextureView(c).also { p.setVideoTextureView(it) } },
                    modifier = fit,
                )
            }
            if (!ready) Text("Loading preview...", color = Color(0xFFB8C4D6), fontSize = 13.sp)
        }
    }
}
