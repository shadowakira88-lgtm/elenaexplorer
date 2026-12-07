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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
fun MediaViewer(src: FileSource, items: List<FEntry>, start: Int, full: Boolean, onClose: () -> Unit) {
    var idx by remember { mutableStateOf(start.coerceIn(0, maxOf(0, items.size - 1))) }
    val e = items[idx]
    val ctx = LocalContext.current
    val isVideo = Thumbs.kindOf(e.name) == 2
    val zoom = remember(idx) { Zoom() }
    // View = previews only (mode false); Open or tapping a preview = play the video (mode true)
    var mode by remember { mutableStateOf(full) }
    var fs by remember { mutableStateOf(true) }
    val playNow = isVideo && mode
    val want = playNow && fs
    LaunchedEffect(want) { VideoFs.on = want }
    DisposableEffect(Unit) { onDispose { VideoFs.on = false } }
    BackHandler { onClose() }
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
                .swipeNav({ if (playNow) !fs else if (isVideo) true else zoom.scale <= 1.01f }) { d -> idx = (idx + d).coerceIn(0, items.size - 1) },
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
                val ee = items[i]
                if (Thumbs.kindOf(ee.name) == 2) {
                    key(ee.path, mode) {
                        if (!mode) {
                            PreviewGrid(src, ee) {
                                mode = true
                                fs = true
                            }
                        } else {
                            var vlc by remember(ee.path) { mutableStateOf(false) }
                            if (vlc) VlcPane(src, ee, seek = fs, onOther = { openFile(ctx, src, ee) })
                            else VideoPane(src, ee, seek = fs, onOther = { openFile(ctx, src, ee) }, onVlc = { vlc = true })
                        }
                    }
                } else {
                    val z = remember(i) { if (i == idx) zoom else Zoom() }
                    ImagePane(src, ee, z)
                }
            }

            // top bar
            Row(
                Modifier.fillMaxWidth().background(Color(0x66000000)).padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VBtn("✕", onClose)
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Text(e.name, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${idx + 1} / ${items.size}", color = Color(0xFFB8C4D6), fontSize = 11.sp)
                }
                if (playNow) VBtn(if (fs) "▭" else "⛶", { fs = !fs })
            }
            // previous / next
            if (idx > 0) Box(Modifier.align(Alignment.CenterStart).padding(6.dp)) { VBtn("◀", { idx-- }, big = true) }
            if (idx < items.size - 1) Box(Modifier.align(Alignment.CenterEnd).padding(6.dp)) { VBtn("▶", { idx++ }, big = true) }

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
        }
    }
}

@Composable
internal fun VBtn(label: String, onClick: () -> Unit, big: Boolean = false) {
    Box(
        Modifier
            .size(if (big) 54.dp else 44.dp)
            .clip(CircleShape)
            .background(Color(0x99000000))
            .kpNav(onClick, shape = CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Color.White, fontSize = if (big) 22.sp else 18.sp) }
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
    val f: File = if (src.id == "local") {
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

@Composable
private fun VideoPane(src: FileSource, e: FEntry, seek: Boolean, onOther: () -> Unit, onVlc: () -> Unit) {
    val ctx = LocalContext.current
    var error by remember(e.path) { mutableStateOf<String?>(null) }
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
            p.setMediaItem(MediaItem.fromUri(uri))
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

    Column(Modifier.fillMaxSize()) {
        Box(
            Modifier.weight(1f).fillMaxWidth().pointerInput(p) {
                detectTapGestures { p?.let { pl -> if (pl.isPlaying) pl.pause() else pl.play() } }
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
            swipe?.let { Text(it, color = Color.White, fontSize = 22.sp, modifier = Modifier.background(Color(0x99000000), androidx.compose.foundation.shape.RoundedCornerShape(10.dp)).padding(12.dp)) }
            val er = error
            if (er != null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                    Text(er, color = Color.White, fontSize = 14.sp)
                    Box(Modifier.padding(top = 12.dp)) { TextButton(onClick = onOther) { Text("Open with another player") } }
                }
            } else if (buffering) {
                Text("Loading...", color = Color(0xFFB8C4D6))
            }
        }
        // controls
        Column(Modifier.fillMaxWidth().background(Color(0xCC000000)).padding(horizontal = 12.dp, vertical = 8.dp)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .size(32.dp)
                    .onSizeChanged { barW = maxOf(1, it.width) }
                    .kpNav(
                        { p?.let { pl -> if (pl.isPlaying) pl.pause() else pl.play() } },
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                        onDir = { d ->
                            val pl = p
                            if (pl != null && (d == 2 || d == 3)) {
                                val step = if (d == 2) -10_000L else 10_000L
                                pl.seekTo((pl.currentPosition + step).coerceIn(0L, if (pl.duration > 0) pl.duration else Long.MAX_VALUE))
                                true
                            } else false
                        },
                    )
                    .pointerInput(p) {
                        detectTapGestures { o -> p?.let { pl -> if (pl.duration > 0) pl.seekTo((pl.duration * (o.x / size.width)).toLong()) } }
                    }
                    .pointerInput(p) {
                        detectHorizontalDragGestures { ch, _ ->
                            p?.let { pl -> if (pl.duration > 0) pl.seekTo((pl.duration * (ch.position.x / size.width).coerceIn(0f, 1f)).toLong()) }
                        }
                    }
                    .drawBehind {
                        val h = 6.dp.toPx()
                        val y = (size.height - h) / 2f
                        drawRect(Color(0x55FFFFFF), Offset(0f, y), Size(size.width, h))
                        val f = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
                        drawRect(Color(0xFF5AA8FF), Offset(0f, y), Size(size.width * f, h))
                        drawCircle(Color.White, 9.dp.toPx(), Offset(size.width * f, size.height / 2f))
                    },
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(fmtTime(pos) + " / " + fmtTime(dur), color = Color.White, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    VBtn("⏹", { p?.let { it.pause(); it.seekTo(0) } })
                    VBtn("⏪", { p?.let { it.seekTo((it.currentPosition - 10_000).coerceAtLeast(0)) } })
                    VBtn(if (playing) "⏸" else "▶", { p?.let { if (it.isPlaying) it.pause() else { if (it.playbackState == Player.STATE_ENDED) it.seekTo(0); it.play() } } }, big = true)
                    VBtn("⏩", { p?.let { it.seekTo(it.currentPosition + 10_000) } })
                    VBtn("Audio", {
                        val pl = p
                        if (pl != null) {
                            val list = ArrayList<Pair<androidx.media3.common.Tracks.Group, Int>>()
                            for (g in pl.currentTracks.groups) if (g.type == androidx.media3.common.C.TRACK_TYPE_AUDIO) for (i in 0 until g.length) list.add(g to i)
                            if (list.size <= 1) {
                                toast(if (list.isEmpty()) "No audio track — opening VLC" else "Only 1 audio track found — trying VLC")
                                onVlc()
                            } else {
                                val cur = list.indexOfFirst { it.first.isTrackSelected(it.second) }
                                val n = list[(cur + 1) % list.size]
                                pl.trackSelectionParameters = pl.trackSelectionParameters.buildUpon()
                                    .setOverrideForType(androidx.media3.common.TrackSelectionOverride(n.first.mediaTrackGroup, n.second)).build()
                                val f = n.first.getTrackFormat(n.second)
                                toast("Audio ${list.indexOf(n) + 1}/${list.size}: " + (f.label ?: f.language ?: "track"))
                            }
                        }
                    })
                    VBtn("VLC", onVlc)
                }
                Box(Modifier.size(1.dp))
            }
        }
    }
}

/** Slide left / right with one finger = next / previous file. It only watches the touch, so other gestures keep working. */
private fun Modifier.swipeNav(enabled: () -> Boolean, onSwipe: (Int) -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var multi = false
        var last = down.position
        while (true) {
            val ev = awaitPointerEvent()
            if (ev.changes.count { it.pressed } > 1) multi = true
            val c = ev.changes.firstOrNull() ?: break
            last = c.position
            if (!c.pressed) break
        }
        val dx = last.x - down.position.x
        val dy = last.y - down.position.y
        if (enabled() && !multi && Math.abs(dx) > 120f && Math.abs(dx) > Math.abs(dy) * 1.5f) onSwipe(if (dx < 0) 1 else -1)
    }
}

/** View mode for a video: four silent 2-second previews from different places in it. Tap one to open the video. */
@Composable
private fun PreviewGrid(src: FileSource, e: FEntry, onOpen: () -> Unit) {
    val fr = listOf(0.12f, 0.37f, 0.62f, 0.87f)
    Column(Modifier.fillMaxSize().padding(top = 64.dp, start = 6.dp, end = 6.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (r in 0..1) {
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (c in 0..1) {
                    val n = r * 2 + c
                    Box(Modifier.weight(1f).fillMaxHeight()) { PreviewTile(src, e, fr[n], n, onOpen) }
                }
            }
        }
    }
}

@Composable
private fun PreviewTile(src: FileSource, e: FEntry, frac: Float, n: Int, onOpen: () -> Unit) {
    val ctx = LocalContext.current
    val still by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, e.path) { value = Thumbs.load(src, e) }
    var shown by remember(e.path, frac) { mutableStateOf(false) }
    val player by produceState<ExoPlayer?>(null, e.path, frac) {
        var made: ExoPlayer? = null
        try {
            delay(250L * n) // start the four one after the other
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
            p.setMediaItem(MediaItem.fromUri(uri))
            p.prepare()
            p.playWhenReady = true
            value = p
        } catch (ex: kotlinx.coroutines.CancellationException) {
            throw ex
        } catch (ex: Throwable) {
        }
        awaitDispose { made?.release() }
    }
    LaunchedEffect(player) {
        val p = player ?: return@LaunchedEffect
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                shown = true
            }
        })
        var startAt = -1L
        while (true) {
            delay(150)
            val d = p.duration
            if (d > 0) {
                if (startAt < 0) {
                    startAt = (d * frac).toLong()
                    p.seekTo(startAt)
                } else if (p.currentPosition >= startAt + 2000 || p.playbackState == Player.STATE_ENDED) {
                    p.seekTo(startAt)
                    p.play()
                }
            }
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
            .background(Color(0xFF101820))
            .kpNav(onOpen, shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
            .clickable(onClick = onOpen),
        contentAlignment = Alignment.Center,
    ) {
        val st = still
        if (st != null && !shown) {
            Image(bitmap = st, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        }
        val p = player
        if (p != null) {
            AndroidView(
                factory = { c -> TextureView(c).also { p.setVideoTextureView(it) } },
                modifier = Modifier.fillMaxSize(),
            )
        }
        Text("▶", color = Color.White, fontSize = 20.sp, modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).background(Color(0x99000000), CircleShape).padding(horizontal = 8.dp, vertical = 2.dp))
    }
}
