package com.elena.explorer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
    val scope = rememberCoroutineScope()
    val ratio = frame?.let { it.width.toFloat() / it.height } ?: 1f
    val ratioNow by rememberUpdatedState(ratio)
    val boxNow by rememberUpdatedState(box)
    val hasFrame by rememberUpdatedState(frame != null)

    fun leave() {
        onBack()
    }
    BackHandler { leave() }

    LaunchedEffect(peerId, ask) {
        withContext(Dispatchers.IO) { try { src.rcRequest() } catch (e: Exception) { } }
        var seq = -1L
        while (isActive) {
            try {
                val r = withContext(Dispatchers.IO) { src.rcFrame(720, 55, seq) }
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
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            }
            delay(4000)
        }
    }

    // where the picture sits inside the box (it is shown "fit"), to turn a finger position into 0..1 of the other screen
    fun norm(p: Offset): Pair<Float, Float> {
        val b = boxNow
        val r = ratioNow
        val bw = b.width.toFloat().coerceAtLeast(1f)
        val bh = b.height.toFloat().coerceAtLeast(1f)
        val (w, h) = if (bw / bh > r) Pair(bh * r, bh) else Pair(bw, bw / r)
        val ox = (bw - w) / 2
        val oy = (bh - h) / 2
        return Pair(((p.x - ox) / w).coerceIn(0f, 1f), ((p.y - oy) / h).coerceIn(0f, 1f))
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

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { leave() }) { Text("<") }
            Text(peerName, fontSize = 16.sp, modifier = Modifier.weight(1f), maxLines = 1, color = MaterialTheme.colorScheme.onSurface)
            TextButton(onClick = { send { src.rcStop() }; leave() }) { Text("Stop") }
        }
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { box = it }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var lastPos = down.position
                        var lastT = down.uptimeMillis
                        var moved = false
                        while (true) {
                            val ev = awaitPointerEvent()
                            val c = ev.changes.firstOrNull() ?: break
                            lastPos = c.position
                            lastT = c.uptimeMillis
                            if ((lastPos - down.position).getDistance() > 24f) moved = true
                            c.consume()
                            if (!c.pressed) break
                        }
                        if (!hasFrame) return@awaitEachGesture
                        val dt = (lastT - down.uptimeMillis).coerceAtLeast(1)
                        val (x1, y1) = norm(down.position)
                        if (moved) {
                            val (x2, y2) = norm(lastPos)
                            send { src.rcSwipe(x1, y1, x2, y2, dt) }
                        } else {
                            send { src.rcTap(x1, y1, if (dt > 450) dt else 50) }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val f = frame
            if (f != null) Image(f, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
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
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(vertical = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            RcBtn(R.drawable.ph_caret_left) { send { src.rcKey("back") } }
            RcBtn(R.drawable.ph_house) { send { src.rcKey("home") } }
            RcBtn(R.drawable.ph_app_window) { send { src.rcKey("recents") } }
            RcBtn(R.drawable.ph_keyboard) { typing = true }
            RcBtn(R.drawable.ph_x_circle) { send { src.rcKey("backspace") } }
        }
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
