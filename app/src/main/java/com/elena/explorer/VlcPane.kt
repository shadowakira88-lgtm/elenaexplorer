package com.elena.explorer

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Plain-HTTP door on 127.0.0.1 so VLC can read a paired device's file: VLC cannot send our token header
 * or trust the pinned certificate, so this forwards each request (with Range) through the pinned client.
 */
object LocalProxy {
    private class Target(val client: OkHttpClient, val url: String, val token: String)

    private val targets = ConcurrentHashMap<String, Target>()
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null

    @Synchronized
    private fun port(): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        server = s
        Thread {
            while (!s.isClosed) {
                val c = try {
                    s.accept()
                } catch (e: Exception) {
                    break
                }
                pool.execute { serve(c) }
            }
        }.also { it.isDaemon = true }.start()
        return s.localPort
    }

    fun url(src: RemoteSource, path: String): String {
        val key = java.util.UUID.randomUUID().toString().replace("-", "")
        targets[key] = Target(src.httpClient(), src.mediaUrl(path), src.tokenValue())
        return "http://127.0.0.1:${port()}/v/$key/" + Uri.encode(path.substringAfterLast('/'))
    }

    private fun serve(sock: Socket) {
        sock.use { so ->
            try {
                val inp = so.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val req = inp.readLine() ?: return
                var range: String? = null
                while (true) {
                    val l = inp.readLine() ?: break
                    if (l.isEmpty()) break
                    if (l.lowercase().startsWith("range:")) range = l.substringAfter(':').trim()
                }
                val key = req.split(" ").getOrNull(1)?.split('/')?.getOrNull(2) ?: return
                val t = targets[key] ?: return
                val rb = Request.Builder().url(t.url).header("X-Token", t.token)
                if (range != null) rb.header("Range", range)
                t.client.newCall(rb.build()).execute().use { r ->
                    val out = so.getOutputStream()
                    val sb = StringBuilder("HTTP/1.1 ${r.code} ${if (r.code == 206) "Partial Content" else "OK"}\r\n")
                    sb.append("Content-Type: application/octet-stream\r\nAccept-Ranges: bytes\r\n")
                    r.header("Content-Range")?.let { sb.append("Content-Range: $it\r\n") }
                    r.header("Content-Length")?.let { sb.append("Content-Length: $it\r\n") }
                    sb.append("Connection: close\r\n\r\n")
                    out.write(sb.toString().toByteArray())
                    r.body?.byteStream()?.use { s ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = s.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    out.flush()
                }
            } catch (e: Exception) {
            }
        }
    }
}

private fun vfmt(ms: Long): String {
    if (ms <= 0) return "0:00"
    val s = ms / 1000
    return if (s >= 3600) String.format("%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60) else String.format("%d:%02d", s / 60, s % 60)
}

/** VLC engine: plays .mov/ProRes, HEVC 10-bit, DTS/TrueHD, AVI with several audio tracks… */
@Composable
fun VlcPane(
    src: FileSource, e: FEntry, seek: Boolean = true, bars: Boolean = true, onBars: (Boolean) -> Unit = {},
    onPrev: (() -> Unit)? = null, onNext: (() -> Unit)? = null, onExo: () -> Unit = {}, onOther: () -> Unit,
) {
    val ctx = LocalContext.current
    var mp by remember(e.path) { mutableStateOf<MediaPlayer?>(null) }
    var error by remember(e.path) { mutableStateOf<String?>(null) }
    var status by remember(e.path) { mutableStateOf("Loading (VLC engine)…") }
    var pos by remember { mutableStateOf(0L) }
    var dur by remember { mutableStateOf(0L) }
    var playing by remember { mutableStateOf(true) }
    var swipe by remember { mutableStateOf<String?>(null) }
    val layout = remember(e.path) { android.view.TextureView(ctx) }
    var tick by remember { mutableStateOf(0) }
    var dlg by remember(e.path) { mutableStateOf(0) } // 1 audio, 2 subtitles, 3 subtitle files
    var folderList by remember(e.path) { mutableStateOf(listOf<FEntry>()) }
    val vscope = androidx.compose.runtime.rememberCoroutineScope()
    val barsRef by androidx.compose.runtime.rememberUpdatedState(bars)
    val onBarsRef by androidx.compose.runtime.rememberUpdatedState(onBars)

    DisposableEffect(e.path) {
        var lib: LibVLC? = null
        var p: MediaPlayer? = null
        var alive = true
        Thread {
            try {
                val u: Uri = if (src is RemoteSource) Uri.parse(LocalProxy.url(src, e.path)) else if (e.path.startsWith("content://") || e.path.startsWith("http")) Uri.parse(e.path) else Uri.fromFile(File(e.path))
                if (!alive) return@Thread
                layout.post {
                    if (!alive) return@post
                    try {
                        val l = LibVLC(ctx, arrayListOf("--network-caching=3000", "--file-caching=1500", "--audio-time-stretch"))
                        lib = l
                        val m = MediaPlayer(l)
                        p = m
                        val vout = m.vlcVout
                        vout.setVideoView(layout)
                        vout.attachViews()
                        layout.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                            if (r - l > 0 && b - t > 0) vout.setWindowSize(r - l, b - t)
                        }
                        if (layout.width > 0 && layout.height > 0) vout.setWindowSize(layout.width, layout.height)
                        m.videoScale = MediaPlayer.ScaleType.SURFACE_BEST_FIT
                        val media = Media(l, u)
                        media.setHWDecoderEnabled(true, false)
                        m.setMedia(media)
                        media.release()
                        m.setEventListener { ev ->
                            when (ev.type) {
                                MediaPlayer.Event.Playing -> status = ""
                                MediaPlayer.Event.Buffering -> status = if (ev.buffering < 100f) "Buffering ${ev.buffering.toInt()}%" else ""
                                MediaPlayer.Event.EncounteredError -> error = "VLC could not play this video"
                                MediaPlayer.Event.EndReached -> playing = false
                            }
                        }
                        m.play()
                        mp = m
                    } catch (t: Throwable) {
                        error = "VLC engine error: ${t.message}"
                    }
                }
            } catch (t: Throwable) {
                error = t.message ?: "Cannot open"
            }
        }.start()
        onDispose {
            alive = false
            val pp = p
            val ll = lib
            try {
                pp?.vlcVout?.detachViews()
            } catch (t: Throwable) {
            }
            // stopping VLC can take a moment: never block the screen for it
            Thread {
                try {
                    pp?.stop()
                    pp?.release()
                    ll?.release()
                } catch (t: Throwable) {
                }
            }.start()
        }
    }

    LaunchedEffect(mp) {
        val m = mp ?: return@LaunchedEffect
        while (true) {
            pos = m.time
            dur = m.length
            playing = m.isPlaying
            delay(400)
        }
    }

    // subtitle files with the same name as the video are added by themselves
    LaunchedEffect(mp) {
        val m = mp ?: return@LaunchedEffect
        val all = folderSubs(src, e)
        folderList = all
        for (f in all.filter { sameName(e, it) }) {
            try {
                val c = subConfig(ctx, src, e, f, false)
                m.addSlave(org.videolan.libvlc.interfaces.IMedia.Slave.Type.Subtitle, c.uri, true)
            } catch (ex: kotlinx.coroutines.CancellationException) {
                throw ex
            } catch (ex: Exception) {
            }
        }
    }

    fun seekTo(t: Long) {
        mp?.let { it.setTime(t.coerceIn(0, if (it.length > 0) it.length else Long.MAX_VALUE)) }
    }

    fun toggle() {
        mp?.let { m -> if (m.isPlaying) m.pause() else m.play() }
    }

    val navCur = KNav.current
    LaunchedEffect(navCur) { tick++ }
    LaunchedEffect(bars, playing, tick, dlg) {
        if (bars && playing && dlg == 0) {
            delay(if (KNav.active) 7000 else 3500)
            onBars(false)
        }
    }

    Box(
        Modifier.fillMaxSize().pointerInput(mp) {
            detectTapGestures(
                onTap = { onBarsRef(!barsRef) },
                onDoubleTap = { o ->
                    tick++
                    when {
                        o.x < size.width / 3f -> seekTo((mp?.time ?: 0L) - 10_000)
                        o.x > size.width * 2f / 3f -> seekTo((mp?.time ?: 0L) + 10_000)
                        else -> toggle()
                    }
                },
            )
        }.pointerInput(mp, seek) {
            if (!seek) return@pointerInput
            var total = 0f
            var base = 0L
            detectHorizontalDragGestures(
                onDragStart = {
                    total = 0f
                    base = mp?.time ?: 0L
                },
                onDragEnd = {
                    val delta = (total / size.width * 120_000f).toLong()
                    seekTo(base + delta)
                    swipe = null
                },
                onDragCancel = { swipe = null },
            ) { _, dx ->
                total += dx
                val delta = (total / size.width * 120_000f).toLong()
                swipe = (if (delta >= 0) "+" else "-") + vfmt(Math.abs(delta)) + "  >  " + vfmt((base + delta).coerceAtLeast(0))
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(factory = { layout }, modifier = Modifier.fillMaxSize())
        swipe?.let { Text(it, color = Color.White, fontSize = 22.sp, modifier = Modifier.background(Color(0x99000000), androidx.compose.foundation.shape.RoundedCornerShape(10.dp)).padding(12.dp)) }
        val er = error
        if (er != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                Text(er, color = Color.White, fontSize = 14.sp)
                Box(Modifier.padding(top = 12.dp)) { androidx.compose.material3.TextButton(onClick = onOther) { Text("Open with another app") } }
            }
        } else if (status.isNotEmpty()) {
            Text(status, color = Color(0xFFB8C4D6))
        }
        // with the controls hidden, any keypad key shows them again
        if (!bars) Box(
            Modifier.fillMaxSize().kpNav(
                { tick++; onBars(true); toggle() },
                shape = androidx.compose.foundation.shape.RoundedCornerShape(0.dp),
                onDir = { d ->
                    tick++
                    onBars(true)
                    if (d == 2) seekTo((mp?.time ?: 0L) - 10_000) else if (d == 3) seekTo((mp?.time ?: 0L) + 10_000)
                    true
                },
                onCur = { if (it) onBars(true) },
            ),
        )
        if (bars && er == null) {
            PlayerControls(
                playing = playing, pos = pos, dur = dur,
                onToggle = { toggle() },
                onSkip = { seekTo((mp?.time ?: 0L) + it) },
                onSeekFrac = { f -> if (dur > 0) seekTo((dur * f).toLong()) },
                onPrev = onPrev, onNext = onNext, touched = { tick++ },
            ) {
                Chip("Audio", { tick++; dlg = 1 }, Modifier.weight(1f))
                Chip("Subtitles", { tick++; dlg = 2 }, Modifier.weight(1f))
                Chip("Normal engine", { onExo() }, Modifier.weight(1f))
            }
        }
    }

    val m0 = mp
    if (dlg == 1 && m0 != null) {
        val tr = (m0.audioTracks ?: emptyArray()).filter { it.id != -1 }
        PickDialog(
            "Audio track",
            tr.map { it.name to (it.id == m0.audioTrack) },
            "No audio track information for this video",
            onPick = { n -> m0.setAudioTrack(tr[n].id); dlg = 0; toast("Audio: " + tr[n].name) },
            onClose = { dlg = 0 },
        )
    } else if (dlg == 2 && m0 != null) {
        val tr = m0.spuTracks ?: emptyArray()
        PickDialog(
            "Subtitles",
            tr.map { (if (it.id == -1) "Off" else it.name) to (it.id == m0.spuTrack) },
            "No subtitles found with this video",
            onPick = { n -> m0.setSpuTrack(tr[n].id); dlg = 0; toast("Subtitles: " + (if (tr[n].id == -1) "off" else tr[n].name)) },
            onClose = { dlg = 0 },
            extra = { TextButton(onClick = { dlg = 3 }, Modifier.fillMaxWidth()) { Text("Add a subtitle file from this folder...", Modifier.fillMaxWidth()) } },
        )
    } else if (dlg == 3 && m0 != null) {
        PickDialog(
            "Subtitle files in this folder",
            folderList.map { it.name to false },
            "No .srt, .vtt or .ass files here",
            onPick = { n ->
                dlg = 0
                val f = folderList[n]
                vscope.launch {
                    try {
                        val c = subConfig(ctx, src, e, f, true)
                        m0.addSlave(org.videolan.libvlc.interfaces.IMedia.Slave.Type.Subtitle, c.uri, true)
                        toast("Subtitles: " + f.name)
                    } catch (ex: kotlinx.coroutines.CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        toast("Cannot load this subtitle: " + (ex.message ?: ""))
                    }
                }
            },
            onClose = { dlg = 2 },
        )
    }
}
