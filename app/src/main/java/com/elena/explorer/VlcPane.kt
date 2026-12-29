package com.elena.explorer

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
fun VlcPane(src: FileSource, e: FEntry, seek: Boolean = true, onOther: () -> Unit) {
    val ctx = LocalContext.current
    var mp by remember(e.path) { mutableStateOf<MediaPlayer?>(null) }
    var error by remember(e.path) { mutableStateOf<String?>(null) }
    var status by remember(e.path) { mutableStateOf("Loading (VLC engine)…") }
    var pos by remember { mutableStateOf(0L) }
    var dur by remember { mutableStateOf(0L) }
    var playing by remember { mutableStateOf(true) }
    var swipe by remember { mutableStateOf<String?>(null) }
    val layout = remember(e.path) { android.view.TextureView(ctx) }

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

    fun seekTo(t: Long) {
        mp?.let { it.setTime(t.coerceIn(0, if (it.length > 0) it.length else Long.MAX_VALUE)) }
    }

    fun cycleAudio() {
        val m = mp ?: return
        val tr = (m.audioTracks ?: emptyArray()).filter { it.id != -1 }
        if (tr.isEmpty()) {
            toast("No audio tracks")
            return
        }
        val i = tr.indexOfFirst { it.id == m.audioTrack }
        val n = tr[(i + 1) % tr.size]
        m.setAudioTrack(n.id)
        toast("Audio ${tr.indexOf(n) + 1}/${tr.size}: ${n.name}")
    }

    fun cycleSub() {
        val m = mp ?: return
        val tr = m.spuTracks ?: emptyArray()
        if (tr.isEmpty()) {
            toast("No subtitles in this video")
            return
        }
        val i = tr.indexOfFirst { it.id == m.spuTrack }
        val n = tr[(i + 1) % tr.size]
        m.setSpuTrack(n.id)
        toast("Subtitles: ${n.name}")
    }

    Column(Modifier.fillMaxSize()) {
        Box(
            Modifier.weight(1f).fillMaxWidth().pointerInput(mp) {
                detectTapGestures { mp?.let { m -> if (m.isPlaying) m.pause() else m.play() } }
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
            swipe?.let { Text(it, color = Color.White, fontSize = 22.sp, modifier = Modifier.background(Color(0x99000000)).padding(12.dp)) }
            val er = error
            if (er != null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                    Text(er, color = Color.White, fontSize = 14.sp)
                    Box(Modifier.padding(top = 12.dp)) { androidx.compose.material3.TextButton(onClick = onOther) { Text("Open with another player") } }
                }
            } else if (status.isNotEmpty()) {
                Text(status, color = Color(0xFFB8C4D6))
            }
        }
        Column(Modifier.fillMaxWidth().background(Color(0xCC000000)).padding(horizontal = 12.dp, vertical = 8.dp)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .size(32.dp)
                    .kpNav(
                        { mp?.let { m -> if (m.isPlaying) m.pause() else m.play() } },
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                        onDir = { d ->
                            if (d == 2 || d == 3) {
                                seekTo((mp?.time ?: 0L) + if (d == 2) -10_000L else 10_000L)
                                true
                            } else false
                        },
                    )
                    .pointerInput(mp) {
                        detectTapGestures { o -> if (dur > 0) seekTo((dur * (o.x / size.width)).toLong()) }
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
                Text(vfmt(pos) + " / " + vfmt(dur) + "  · VLC", color = Color.White, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    VBtn("⏪", { seekTo(pos - 10_000) })
                    VBtn(if (playing) "⏸" else "▶", { mp?.let { m -> if (m.isPlaying) m.pause() else m.play() } }, big = true)
                    VBtn("⏩", { seekTo(pos + 10_000) })
                    VBtn("Audio", { cycleAudio() })
                    VBtn("Sub", { cycleSub() })
                }
                Box(Modifier.size(1.dp))
            }
        }
    }
}
