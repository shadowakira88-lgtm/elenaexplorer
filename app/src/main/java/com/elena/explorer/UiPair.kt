package com.elena.explorer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun qrBitmap(text: String, size: Int = 720): Bitmap {
    val hints = mapOf<EncodeHintType, Any>(
        EncodeHintType.MARGIN to 2,
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
    )
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
    val px = IntArray(size * size)
    for (y in 0 until size) {
        for (x in 0 until size) {
            px[y * size + x] = if (m.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
    }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
}

@Composable
fun MyCodeScreen(onBack: () -> Unit) {
    BackHandler { onBack() }
    val ctx = LocalContext.current
    val lan by ServerState.lanAddrs.collectAsState()
    val web by ServerState.webIp.collectAsState()
    val ext by ServerState.routerExtIp.collectAsState()
    val running by ServerState.running.collectAsState()
    val code = remember(lan, web, ext, running) { Pairing.makeCode() }
    val bmp = remember(code) { qrBitmap(code) }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row {
            TextButton(onClick = onBack) { Text("< Back") }
        }
        Text("My pairing code", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(
            "On the other phone: Add device > Scan QR. Anyone who gets this code can control the files on this phone, " +
                "so only share it with yourself.",
            fontSize = 14.sp,
        )
        if (!running) {
            Text(
                "Sharing is OFF - turn it on from the home screen, otherwise the other phone cannot connect.",
                color = MaterialTheme.colorScheme.error,
                fontSize = 14.sp,
            )
        }
        Box(Modifier.fillMaxWidth().background(Color.White).padding(8.dp)) {
            Image(bitmap = bmp.asImageBitmap(), contentDescription = "Pairing QR code", modifier = Modifier.fillMaxWidth())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Shadow Explorer code", code))
                toast("Code copied")
            }) { Text("Copy code") }
            OutlinedButton(onClick = {
                val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, code)
                ctx.startActivity(Intent.createChooser(i, "Send code").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("Send") }
        }
        Text("Addresses inside this code:", fontWeight = FontWeight.Bold, fontSize = 13.sp)
        ServerState.addresses().forEach { Text(it, fontSize = 13.sp) }
        SelectionContainer {
            Text(code, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun AddDeviceScreen(onBack: () -> Unit) {
    BackHandler { onBack() }
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<Peer?>(null) }

    val scan = rememberLauncherForActivityResult(ScanContract()) { r ->
        val c = r.contents
        if (c != null) text = c
    }

    fun connect() {
        val p = Pairing.parse(text)
        if (p == null) {
            msg = "That code is not valid"
            return
        }
        if (p.id == Prefs.deviceId) {
            msg = "That is this phone's own code"
            return
        }
        busy = true
        msg = null
        pending = null
        appScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    val base = Net.resolveBase(p, true)
                    Pair(base, Net.pingAt(p, base))
                }
                val info = res.second
                val addrs = ArrayList<String>()
                addrs += res.first
                info.optJSONArray("addrs")?.let { a ->
                    for (i in 0 until a.length()) addrs += a.getString(i)
                }
                addrs += p.addrs
                val name = info.optString("name", p.name)
                val saved = p.copy(name = name, addrs = addrs.distinct().take(8))
                Prefs.savePeer(saved)
                // let the other device list this phone too (no QR/typing needed over there)
                appScope.launch(Dispatchers.IO) {
                    if (Net.introduce(saved)) Prefs.markIntroduced(saved.id)
                }
                toast("Paired with $name")
                onBack()
            } catch (e: Exception) {
                msg = e.message ?: "Could not connect"
                pending = p
            } finally {
                busy = false
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row {
            TextButton(onClick = onBack) { Text("< Back") }
        }
        Text("Add device", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(
            "Open \"My pairing code\" on the other phone (sharing must be ON there), then scan its QR or paste the code. " +
                "Do the same in the other direction if you also want to control this phone from that one.",
            fontSize = 14.sp,
        )
        Button(onClick = {
            val o = ScanOptions()
            o.setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            o.setPrompt("Scan the QR on the other phone")
            o.setBeepEnabled(false)
            o.setOrientationLocked(false)
            scan.launch(o)
        }) { Text("Scan QR code") }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text("Or paste the code here") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
            maxLines = 6,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val t = cm.primaryClip?.getItemAt(0)?.text?.toString()
                if (t != null) text = t else toast("Clipboard is empty")
            }) { Text("Paste") }
            Button(onClick = { connect() }, enabled = !busy && text.isNotBlank()) {
                Text(if (busy) "Connecting..." else "Connect")
            }
        }
        msg?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 14.sp) }
        pending?.let { p ->
            Text(
                "You can still save it and try again later (for example when you are on the same Wi-Fi).",
                fontSize = 13.sp,
            )
            OutlinedButton(onClick = {
                Prefs.savePeer(p)
                toast("Saved ${p.name}")
                onBack()
            }) { Text("Save anyway") }
        }
        Box(Modifier.size(1.dp))
    }
}
