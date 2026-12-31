package com.elena.explorer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

/** Sees and controls the screen of a paired device (phone, tablet, TV box or a PC running the Shadow Explorer PC app). */
@Composable
fun RemoteControlScreen(peerId: String, onBack: () -> Unit) {
    val src = remember(peerId) { RemoteSource(peerId) }
    val peerName = Prefs.peers.value.firstOrNull { it.id == peerId }?.name ?: "Device"
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }
    var msg by remember { mutableStateOf("Connecting...") }
    var box by remember { mutableStateOf(IntSize.Zero) }
    var typing by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf(0) }
    var inputOff by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var displays by remember { mutableStateOf(1) }
    var display by remember { mutableStateOf(0) }
    var dNames by remember { mutableStateOf<List<String>>(emptyList()) }
    var pickDisplay by remember { mutableStateOf(false) }
    var resetSeq by remember { mutableStateOf(0) }
    var stretch by remember { mutableStateOf(false) } // fill the whole screen (slightly stretched) instead of fitting inside it
    var quality by remember { mutableStateOf(2) } // 0 fast, 1 normal, 2 sharp
    val qualityNow by rememberUpdatedState(quality)
    val stretchNow by rememberUpdatedState(stretch)
    var kind by remember { mutableStateOf("") } // what the other screen is: windows, linux or android
    var remoteW by remember { mutableStateOf(0) }
    val kindNow by rememberUpdatedState(kind)
    val remoteWNow by rememberUpdatedState(remoteW)
    // zoom and move of the picture. Changed only while "adjust" is on (the = button); it stays as it is when the buttons are hidden again.
    var zoom by remember { mutableStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var bars by remember { mutableStateOf(false) } // adjust mode: top and bottom bars, shown with the floating button
    val zoomNow by rememberUpdatedState(zoom)
    val panNow by rememberUpdatedState(pan)
    val adjustNow by rememberUpdatedState(bars)
    val scope = rememberCoroutineScope()
    val ratio = frame?.let { it.width.toFloat() / it.height } ?: 1f
    val ratioNow by rememberUpdatedState(ratio)
    val boxNow by rememberUpdatedState(box)
    val hasFrame by rememberUpdatedState(frame != null)

    fun leave() {
        appScope.launch(Dispatchers.IO) { try { src.rcCursor(true) } catch (e: Exception) { } }
        onBack()
    }
    BackHandler { leave() }

    LaunchedEffect(peerId, ask) {
        withContext(Dispatchers.IO) { try { src.rcRequest() } catch (e: Exception) { } }
        var seq = -1L
        var seenReset = resetSeq
        while (isActive) {
            try {
                if (seenReset != resetSeq) { seenReset = resetSeq; seq = -1L }
                val (fw, fq) = when (qualityNow) { 0 -> 720 to 55; 1 -> 1280 to 70; else -> 1920 to 80 }
                val r = withContext(Dispatchers.IO) { src.rcFrame(fw, fq, seq) }
                if (r.jpeg != null) {
                    val bmp = android.graphics.BitmapFactory.decodeByteArray(r.jpeg, 0, r.jpeg.size)
                    if (bmp != null) {
                        frame = bmp.asImageBitmap()
                        msg = ""
                    }
                    seq = r.seq
                    delay(40)
                } else {
                    delay(100)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                msg = e.message ?: "Cannot reach the device"
                if ((e as? SourceException)?.status == 409) seq = -1L
                delay(1500)
            }
        }
    }

    // is touch control switched on at the other end? (ask now and then, so the user is told instead of nothing happening)
    LaunchedEffect(peerId, ask) {
        while (isActive) {
            try {
                val i = withContext(Dispatchers.IO) { src.rcInfo() }
                inputOff = !i.optBoolean("input", true)
                kind = i.optString("platform", "")
                remoteW = i.optInt("w", 0)
                displays = i.optInt("displays", 1).coerceAtLeast(1)
                display = i.optInt("display", 0)
                val na = i.optJSONArray("names")
                dNames = if (na == null) emptyList() else (0 until na.length()).map { na.getString(it) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            }
            delay(4000)
        }
    }

    // where the picture sits inside the box (it is shown "fit"), to turn a finger position into 0..1 of the other screen
    fun norm(p0: Offset): Pair<Float, Float> {
        val b = boxNow
        // undo the zoom and move of the picture first
        val ctr = Offset(b.width / 2f, b.height / 2f)
        val p = if (zoomNow != 1f || panNow != Offset.Zero) ctr + (p0 - ctr - panNow) / zoomNow else p0
        val r = ratioNow
        val bw = b.width.toFloat().coerceAtLeast(1f)
        val bh = b.height.toFloat().coerceAtLeast(1f)
        if (stretchNow) return Pair((p.x / bw).coerceIn(0f, 1f), (p.y / bh).coerceIn(0f, 1f))
        val (w, h) = if (bw / bh > r) Pair(bh * r, bh) else Pair(bw, bw / r)
        val ox = (bw - w) / 2
        val oy = (bh - h) / 2
        return Pair(((p.x - ox) / w).coerceIn(0f, 1f), ((p.y - oy) / h).coerceIn(0f, 1f))
    }

    // zoom by a factor around a point of the box, and move by [dp]; the picture never leaves the box
    fun zoomBy(f: Float, focus: Offset, dp: Offset = Offset.Zero) {
        val z0 = zoomNow
        val z1 = (z0 * f).coerceIn(1f, 6f)
        val b = boxNow
        val c = Offset(b.width / 2f, b.height / 2f)
        val raw = (focus + dp) - c - (focus - c - panNow) * (z1 / z0)
        val mx = (z1 - 1f) * b.width / 2f
        val my = (z1 - 1f) * b.height / 2f
        zoom = z1
        pan = if (z1 <= 1.001f) Offset.Zero else Offset(raw.x.coerceIn(-mx, mx), raw.y.coerceIn(-my, my))
    }

    fun send(block: suspend () -> Unit) {
        scope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                note = e.message ?: "Failed"
                if ((e as? SourceException)?.status == 409) inputOff = true
            }
        }
    }

    // pointer events leave in the order they happened (press, moves, lift)
    val outbox = remember { Channel<suspend () -> Unit>(Channel.UNLIMITED) }
    val movesWaiting = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    LaunchedEffect(outbox) {
        for (job in outbox) {
            withContext(Dispatchers.IO) {
                try {
                    job()
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    note = e.message ?: "Failed"
                    if ((e as? SourceException)?.status == 409) inputOff = true
                }
            }
        }
    }
    fun sendOrdered(block: suspend () -> Unit) {
        outbox.trySend(block)
    }
    fun sendMove(x: Float, y: Float) {
        if (movesWaiting.get() >= 2) return
        movesWaiting.incrementAndGet()
        outbox.trySend { try { src.rcMouse(x, y, "move", "l") } finally { movesWaiting.decrementAndGet() } }
    }

    var mode by remember { mutableStateOf(0) } // 0 touch screen, 1 mouse (touchpad), 2 TV remote
    // touch mode: no pointer picture on the other screen; mouse mode: the pointer is shown
    LaunchedEffect(mode, kind) {
        if (kind.isNotEmpty()) sendOrdered { src.rcCursor(mode == 1) }
    }
    val modeNow by rememberUpdatedState(mode)
    val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    // size in px of the picture of the other screen inside the box
    fun pic(): Pair<Float, Float> {
        val b = boxNow
        val r = ratioNow
        val bw = b.width.toFloat().coerceAtLeast(1f)
        val bh = b.height.toFloat().coerceAtLeast(1f)
        return if (bw / bh > r) Pair(bh * r, bh) else Pair(bw, bw / r)
    }

    val screenBox: @Composable (Modifier) -> Unit = { mod ->
        Box(
            mod
                .onSizeChanged { box = it }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (adjustNow) {
                            // adjusting the view: pinch with two fingers to zoom, drag to move the picture
                            while (true) {
                                val ev = awaitPointerEvent()
                                if (ev.changes.none { it.pressed }) break
                                val zc = ev.calculateZoom()
                                val pc = ev.calculatePan()
                                val ctr = ev.calculateCentroid(useCurrent = false)
                                if ((zc != 1f || pc != Offset.Zero) && ctr.isSpecified) zoomBy(zc, ctr, pc)
                                ev.changes.forEach { it.consume() }
                            }
                            return@awaitEachGesture
                        }
                        val m = modeNow
                        if (m == 0 && hasFrame && kindNow == "android") {
                            // touch mode on an Android screen: this finger is a real finger there (press, move, lift)
                            val (x0, y0) = norm(down.position)
                            sendOrdered { src.rcMouse(x0, y0, "down", "l") }
                            var pos = down.position
                            var sentAt = 0L
                            while (true) {
                                val ev = awaitPointerEvent()
                                val c = ev.changes.firstOrNull() ?: break
                                c.consume()
                                pos = c.position
                                if (!c.pressed) break
                                if (c.uptimeMillis - sentAt >= 40) {
                                    sentAt = c.uptimeMillis
                                    val (mx, my) = norm(pos)
                                    sendMove(mx, my)
                                }
                            }
                            val (ux, uy) = norm(pos)
                            sendOrdered { src.rcMouse(ux, uy, "up", "l") }
                            return@awaitEachGesture
                        }
                        if (m == 0 && hasFrame && (kindNow == "windows" || kindNow == "linux")) {
                            // touch mode on a PC or Pi: like a touch screen. Tap = click, drag = scroll,
                            // hold then lift = right-click menu, hold then drag = highlight or move
                            val (sx, sy) = norm(down.position)
                            var pos = down.position
                            val first = withTimeoutOrNull(500L) {
                                var r = 0
                                while (r == 0) {
                                    val ev = awaitPointerEvent()
                                    val c = ev.changes.firstOrNull() ?: return@withTimeoutOrNull 1
                                    c.consume()
                                    pos = c.position
                                    if (!c.pressed) r = 1 else if ((pos - down.position).getDistance() > 24f) r = 2
                                }
                                r
                            }
                            if (first == 1) {
                                sendOrdered { src.rcMouse(sx, sy, "down", "l") }
                                sendOrdered { src.rcMouse(sx, sy, "up", "l") }
                            } else if (first == 2) {
                                val (pw, _) = pic()
                                val scale = if (remoteWNow > 0) remoteWNow / (pw * zoomNow) else 1f
                                // the wheel acts on the window under the pointer, so put the pointer where the finger went down
                                // (on the display that is shown, not wherever it was left)
                                sendOrdered { src.rcMouse(sx, sy, "move", "l") }
                                var lx = down.position.x
                                var ly = down.position.y
                                var accV = 0f
                                var accH = 0f
                                var cur = pos
                                while (true) {
                                    accV += (cur.y - ly) * scale * 1.5f
                                    accH -= (cur.x - lx) * scale * 1.5f
                                    lx = cur.x
                                    ly = cur.y
                                    val v = accV.toInt()
                                    val h = accH.toInt()
                                    if (kotlin.math.abs(v) >= 10 || kotlin.math.abs(h) >= 10) {
                                        accV -= v
                                        accH -= h
                                        sendOrdered { src.rcWheel(v, h) }
                                    }
                                    val ev = awaitPointerEvent()
                                    val c = ev.changes.firstOrNull() ?: break
                                    c.consume()
                                    cur = c.position
                                    if (!c.pressed) break
                                }
                            } else {
                                // held
                                var dragging = false
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val c = ev.changes.firstOrNull() ?: break
                                    c.consume()
                                    pos = c.position
                                    if (!dragging && (pos - down.position).getDistance() > 24f) {
                                        dragging = true
                                        sendOrdered { src.rcMouse(sx, sy, "down", "l") }
                                    }
                                    if (!c.pressed) break
                                    if (dragging) {
                                        val (mx, my) = norm(pos)
                                        sendMove(mx, my)
                                    }
                                }
                                if (dragging) {
                                    val (ux, uy) = norm(pos)
                                    sendOrdered { src.rcMouse(ux, uy, "up", "l") }
                                } else {
                                    sendOrdered { src.rcMouse(sx, sy, "down", "r") }
                                    sendOrdered { src.rcMouse(sx, sy, "up", "r") }
                                }
                            }
                            return@awaitEachGesture
                        }
                        var lastPos = down.position
                        var lastT = down.uptimeMillis
                        var moved = false
                        var accX = 0f
                        var accY = 0f
                        var lastSendT = 0L
                        fun flush() {
                            if (accX == 0f && accY == 0f) return
                            val (pw, ph) = pic()
                            val dx = accX / (pw * zoomNow) * 1.6f
                            val dy = accY / (ph * zoomNow) * 1.6f
                            accX = 0f
                            accY = 0f
                            send { src.rcMove(dx, dy) }
                        }
                        while (true) {
                            val ev = awaitPointerEvent()
                            val c = ev.changes.firstOrNull() ?: break
                            accX += c.position.x - lastPos.x
                            accY += c.position.y - lastPos.y
                            lastPos = c.position
                            lastT = c.uptimeMillis
                            if ((lastPos - down.position).getDistance() > 24f) moved = true
                            c.consume()
                            if (m == 1 && moved && lastT - lastSendT >= 60) {
                                lastSendT = lastT
                                flush()
                            }
                            if (!c.pressed) break
                        }
                        if (!hasFrame) return@awaitEachGesture
                        val dt = (lastT - down.uptimeMillis).coerceAtLeast(1)
                        when (m) {
                            1 -> {
                                if (moved) flush() else send { src.rcClick(if (dt > 500) "r" else "l") }
                            }
                            2 -> {
                                if (moved) {
                                    val ddx = lastPos.x - down.position.x
                                    val ddy = lastPos.y - down.position.y
                                    val k = if (kotlin.math.abs(ddx) > kotlin.math.abs(ddy)) (if (ddx > 0) "right" else "left") else (if (ddy > 0) "down" else "up")
                                    send { src.rcDpad(k) }
                                } else send { src.rcDpad("ok") }
                            }
                            else -> {
                                val (x1, y1) = norm(down.position)
                                if (moved) {
                                    val (x2, y2) = norm(lastPos)
                                    send { src.rcSwipe(x1, y1, x2, y2, dt) }
                                } else {
                                    send { src.rcTap(x1, y1, if (dt > 450) dt else 50) }
                                }
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val f = frame
            if (f != null) Image(
                f, null,
                Modifier.fillMaxSize().graphicsLayer {
                    scaleX = zoom
                    scaleY = zoom
                    translationX = pan.x
                    translationY = pan.y
                },
                contentScale = if (stretch) ContentScale.FillBounds else ContentScale.Fit,
                filterQuality = androidx.compose.ui.graphics.FilterQuality.High,
            )
            if (inputOff || note.isNotEmpty()) {
                Column(Modifier.align(Alignment.TopCenter).fillMaxWidth().background(Color(0xCC5A1E1E)).padding(8.dp)) {
                    Text(
                        if (inputOff) "View only: touch control is OFF on $peerName. On that device open Shadow Explorer > Home > Remote control of this device > Turn on touch control (it shows the steps)."
                        else note,
                        color = Color.White,
                        fontSize = 12.sp,
                    )
                }
            }
            if (msg.isNotEmpty()) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                    Text(msg, color = Color.White, fontSize = 14.sp)
                    OutlinedButton(onClick = { ask++ }) { Text("Ask the device again") }
                }
            }
        }
    }

    // full screen: system bars hidden, and the phone turns the same way as the other screen (a TV box is sideways)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val act = remember(ctx) { generateSequence(ctx) { (it as? android.content.ContextWrapper)?.baseContext }.firstOrNull { it is android.app.Activity } as? android.app.Activity }
    androidx.compose.runtime.DisposableEffect(act) {
        val before = act?.requestedOrientation ?: android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        if (act != null) {
            val c = androidx.core.view.WindowInsetsControllerCompat(act.window, act.window.decorView)
            c.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (act != null) {
                act.requestedOrientation = before
                androidx.core.view.WindowInsetsControllerCompat(act.window, act.window.decorView).show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
        }
    }
    val wide = frame?.let { it.width >= it.height }
    LaunchedEffect(wide) {
        if (act != null && wide != null) {
            act.requestedOrientation = if (wide) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }

    val barColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        screenBox(Modifier.fillMaxSize())

        if (bars) {
            Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().background(barColor).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { leave() }) { Text("<") }
                Text(peerName, fontSize = 16.sp, modifier = Modifier.weight(1f), maxLines = 1, color = MaterialTheme.colorScheme.onSurface)
                if (zoom > 1.01f) TextButton(onClick = { zoom = 1f; pan = Offset.Zero }) { Text("Reset " + String.format("%.1f", zoom) + "x") }
                if (displays > 1) TextButton(onClick = { pickDisplay = true }) { Text("Screen ${display + 1}/$displays") }
                TextButton(onClick = { quality = (quality + 2) % 3; toast("Picture: ${listOf("Fast", "Normal", "Sharp")[quality]}") }) { Text(listOf("Fast", "Normal", "Sharp")[quality]) }
                TextButton(onClick = { stretch = !stretch }) { Text(if (stretch) "Fill" else "Fit") }
                TextButton(onClick = { send { src.rcStop() }; leave() }) { Text("Stop") }
            }
            Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(barColor).padding(vertical = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                RcBtn(R.drawable.ph_caret_left) { send { src.rcKey("back") } }
                RcBtn(R.drawable.ph_house) { send { src.rcKey("home") } }
                RcBtn(R.drawable.ph_app_window) { send { src.rcKey("recents") } }
                RcBtn(R.drawable.ph_keyboard) { typing = true }
                RcBtn(R.drawable.ph_x_circle) { send { src.rcKey("backspace") } }
                RcBtn(if (mode == 0) R.drawable.ph_hand_pointing else if (mode == 1) R.drawable.ph_mouse_simple else R.drawable.ph_game_controller) {
                    mode = (mode + 1) % 3
                    toast(if (mode == 0) "Touch screen mode" else if (mode == 1) "Mouse mode: drag to move the pointer, tap to click" else "TV remote mode: swipe or use the arrows, tap = OK")
                }
            }
        }

        if (mode != 0) {
            Box(
                (if (landscape) Modifier.align(Alignment.CenterEnd) else Modifier.align(Alignment.BottomCenter).padding(bottom = if (bars) 64.dp else 8.dp)),
            ) {
                RcPanel(
                    mode, landscape, send = { act2 -> send(act2) }, src = src, zoomMode = bars,
                    onZoom = { n -> zoomBy(Math.pow(1.2, n.toDouble()).toFloat(), Offset(box.width / 2f, box.height / 2f)) },
                )
            }
        }

        // floating button (drag it anywhere): shows or hides the top and bottom bars
        Box(
            Modifier.align(Alignment.TopStart).padding(top = 40.dp, start = 8.dp)
                .rcOff("toggle").rcGrab("toggle")
                .size(44.dp)
                .background(RC_BTN, androidx.compose.foundation.shape.CircleShape)
                .clickable { bars = !bars },
            contentAlignment = Alignment.Center,
        ) { Text(if (bars) "x" else "=", color = Color.White, fontSize = 20.sp) }
    }

    if (pickDisplay) {
        AlertDialog(
            onDismissRequest = { pickDisplay = false },
            title = { Text("Choose the display to see and control") },
            text = {
                Column {
                    for (i in 0 until displays) {
                        TextButton(onClick = {
                            pickDisplay = false
                            display = i
                            send { src.rcDisplay(i); resetSeq++ }
                        }) { Text((dNames.getOrNull(i) ?: "Display ${i + 1}") + if (i == display) "  (now)" else "") }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { pickDisplay = false }) { Text("Close") } },
        )
    }

    if (typing) {
        TextPrompt(
            title = { Text("Type on $peerName") },
            initial = "",
            confirmLabel = "Send",
            onDismiss = { typing = false },
            onConfirm = { t ->
                typing = false
                if (t.isNotEmpty()) send { src.rcText(t) }
            },
        )
    }
}

@Composable
private fun RcBtn(icon: Int, onClick: () -> Unit) {
    val sh = androidx.compose.foundation.shape.RoundedCornerShape(12.dp)
    Box(
        Modifier.size(52.dp).kpNav(onClick, shape = sh).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { PhIcon(icon, size = 28.dp) }
}

private val RC_BTN = Color(0xFF2B3140).copy(alpha = 0.8f) // 20% see-through

/** Where the user dragged a floating button to (kept while the app runs). */
private val rcDrag = androidx.compose.runtime.mutableStateMapOf<String, Offset>()

private fun Modifier.rcOff(key: String): Modifier = this.offset {
    val o = rcDrag[key] ?: Offset.Zero
    androidx.compose.ui.unit.IntOffset(o.x.toInt(), o.y.toInt())
}

private fun Modifier.rcGrab(key: String): Modifier = this.pointerInput(key) {
    detectDragGestures { c, d ->
        c.consume()
        rcDrag[key] = (rcDrag[key] ?: Offset.Zero) + d
    }
}

/** Buttons that sit outside the picture: at the right edge when the phone is sideways, under the picture when upright. 80% see-through. */
@Composable
private fun RcPanel(mode: Int, vertical: Boolean, send: (suspend () -> Unit) -> Unit, src: RemoteSource, zoomMode: Boolean, onZoom: (Int) -> Unit) {
    @Composable
    fun B(label: String?, icon: Int?, act: suspend () -> Unit) {
        Box(
            Modifier.padding(3.dp).rcOff("b$mode" + (label ?: icon.toString())).rcGrab("b$mode" + (label ?: icon.toString())).size(44.dp)
                .background(RC_BTN, androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                .clickable { send(act) },
            contentAlignment = Alignment.Center,
        ) {
            if (icon != null) PhIcon(icon, size = 24.dp, tint = Color.White)
            if (label != null) Text(label, color = Color.White, fontSize = 14.sp)
        }
    }

    @Composable
    fun Gap() = Box(Modifier.padding(3.dp).size(44.dp))

    val mod = Modifier.padding(6.dp)
    if (mode == 1) {
        val left = @Composable { B("L", null) { src.rcClick("l") } }
        val right = @Composable { B("Menu", null) { src.rcClick("r") } }
        val back = @Composable { B(null, R.drawable.ph_arrow_left) { src.rcKey("back") } }
        val fwd = @Composable { B(null, R.drawable.ph_arrow_right) { src.rcKey("forward") } }
        if (vertical) {
            Column(mod, verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Row { left(); right() }
                Row { back(); fwd() }
                ScrollPad(src, send, zoomMode, onZoom)
            }
        } else {
            Row(mod.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) { left(); right(); back(); fwd(); ScrollPad(src, send, zoomMode, onZoom) }
        }
    } else {
        Column(
            if (vertical) mod else mod.fillMaxWidth(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row { B(null, R.drawable.ph_arrow_left) { src.rcKey("back") }; B(null, R.drawable.ph_caret_up) { src.rcDpad("up") }; B(null, R.drawable.ph_house) { src.rcKey("home") } }
            Row { B(null, R.drawable.ph_caret_left) { src.rcDpad("left") }; B("OK", null) { src.rcDpad("ok") }; B(null, R.drawable.ph_caret_right) { src.rcDpad("right") } }
            Row { Gap(); B(null, R.drawable.ph_caret_down) { src.rcDpad("down") }; Gap() }
        }
    }
}

/** A box to slide a finger in: up/down/left/right turn the mouse wheel that way. */
@Composable
private fun ScrollPad(src: RemoteSource, send: (suspend () -> Unit) -> Unit, zoomMode0: Boolean, onZoom0: (Int) -> Unit) {
    val zoomMode by rememberUpdatedState(zoomMode0)
    val onZoom by rememberUpdatedState(onZoom0)
    Column(Modifier.rcOff("scrollpad"), horizontalAlignment = Alignment.CenterHorizontally) {
    Box(
        Modifier.size(width = 88.dp, height = 16.dp).rcGrab("scrollpad")
            .background(RC_BTN, androidx.compose.foundation.shape.RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) { Text("drag", color = Color.White.copy(alpha = 0.7f), fontSize = 9.sp) }
    Box(
        Modifier.padding(3.dp).size(88.dp)
            .background(RC_BTN, androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
            .pointerInput(Unit) {
                val step = 40.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var last = down.position
                    var ax = 0f
                    var ay = 0f
                    while (true) {
                        val ev = awaitPointerEvent()
                        val c = ev.changes.firstOrNull() ?: break
                        ax += c.position.x - last.x
                        ay += c.position.y - last.y
                        last = c.position
                        c.consume()
                        if (zoomMode) {
                            // adjusting the view: sliding up zooms in, down zooms out
                            val nz = (ay / step).toInt()
                            if (nz != 0) { ay -= nz * step; ax = 0f; onZoom(-nz) }
                            if (!c.pressed) break
                            continue
                        }
                        // one wheel notch for every step of finger movement along the stronger direction
                        val horizontal = kotlin.math.abs(ax) > kotlin.math.abs(ay)
                        val n = ((if (horizontal) ax else ay) / step).toInt()
                        if (n != 0) {
                            if (horizontal) { ax -= n * step; ay = 0f; send { src.rcScroll(n, 0) } }
                            else { ay -= n * step; ax = 0f; send { src.rcScroll(0, n) } }
                        }
                        if (!c.pressed) break
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) { Text(if (zoomMode) "zoom" else "scroll", color = Color.White.copy(alpha = 0.7f), fontSize = 11.sp) }
    }
}
