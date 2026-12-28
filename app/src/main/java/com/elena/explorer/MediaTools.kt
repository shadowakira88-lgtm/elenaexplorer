package com.elena.explorer

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

// ------------------------------------------------------------------------------------------------
// Share
// ------------------------------------------------------------------------------------------------

fun mimeOf(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "*/*"

/** Opens the Android share sheet for a file that is on this phone. */
fun shareLocalFile(ctx: Context, f: File, mime: String) {
    try {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val send = Intent(Intent.ACTION_SEND).setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (ex: Exception) {
        toast(ex.message ?: "Cannot share this file")
    }
}

/** Shares a file from this phone or from a paired device (it is downloaded to the cache first). */
fun shareFile(ctx: Context, src: FileSource, e: FEntry) {
    appScope.launch {
        try {
            val f: File = if (src.id == "local") {
                File(e.path)
            } else {
                if (e.size > 300L * 1024 * 1024) {
                    toast("File is big - copy it to this phone first")
                    return@launch
                }
                toast("Preparing ${e.name}...")
                withContext(Dispatchers.IO) {
                    val dir = File(ctx.cacheDir, "share")
                    dir.deleteRecursively()
                    dir.mkdirs()
                    val out = File(dir, e.name)
                    src.openRead(e.path).use { i -> out.outputStream().use { o -> i.copyTo(o, 256 * 1024) } }
                    out
                }
            }
            shareLocalFile(ctx, f, mimeOf(e.name))
        } catch (ex: Exception) {
            toast(ex.message ?: "Cannot share this file")
        }
    }
}

/** Shares one or more files (folders are skipped). Files on a paired device are downloaded to the cache first. */
fun shareFiles(ctx: Context, src: FileSource, list: List<FEntry>) {
    val files = list.filter { !it.dir }
    if (files.isEmpty()) {
        toast(if (list.isEmpty()) "Nothing selected" else "Folders cannot be shared - pick files")
        return
    }
    if (files.size != list.size) toast("Folders are skipped - only files are shared")
    if (files.size == 1) {
        shareFile(ctx, src, files[0])
        return
    }
    appScope.launch {
        try {
            val locals = ArrayList<File>()
            if (src.id == "local") {
                files.forEach { locals += File(it.path) }
            } else {
                toast("Preparing ${files.size} files...")
                withContext(Dispatchers.IO) {
                    val dir = File(ctx.cacheDir, "share")
                    dir.deleteRecursively()
                    dir.mkdirs()
                    files.forEachIndexed { i, e ->
                        if (e.size > 300L * 1024 * 1024) {
                            toast("${e.name} is big - skipped, copy it to this phone first")
                        } else {
                            val sub = File(dir, i.toString())
                            sub.mkdirs()
                            val out = File(sub, e.name)
                            src.openRead(e.path).use { ins -> out.outputStream().use { o -> ins.copyTo(o, 256 * 1024) } }
                            locals += out
                        }
                    }
                }
            }
            if (locals.isEmpty()) return@launch
            val uris = ArrayList(locals.map { FileProvider.getUriForFile(ctx, ctx.packageName + ".files", it) })
            val kinds = locals.map { mimeOf(it.name) }.distinct()
            val type = when {
                kinds.size == 1 -> kinds[0]
                kinds.all { it.startsWith("image/") } -> "image/*"
                kinds.all { it.startsWith("video/") } -> "video/*"
                else -> "*/*"
            }
            val send = Intent(Intent.ACTION_SEND_MULTIPLE).setType(type)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ctx.startActivity(Intent.createChooser(send, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (ex: Exception) {
            toast(ex.message ?: "Cannot share these files")
        }
    }
}

// ------------------------------------------------------------------------------------------------
// Picture editor: pen + text, then Save (new copy) or Share without saving
// ------------------------------------------------------------------------------------------------

private class PenStroke(val color: Int, val width: Float) {
    val pts = mutableStateListOf<Offset>()
}

private class TextItem(val text: String, val at: Offset, val color: Int, val size: Float)

private val PALETTE = listOf(
    0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFFF3B30.toInt(), 0xFFFFD60A.toInt(), 0xFF34C759.toInt(), 0xFF0A84FF.toInt(),
)

private fun drawAll(c: Canvas, strokes: List<PenStroke>, texts: List<TextItem>) {
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    p.style = Paint.Style.STROKE
    p.strokeCap = Paint.Cap.ROUND
    p.strokeJoin = Paint.Join.ROUND
    for (s in strokes) {
        if (s.pts.isEmpty()) continue
        p.color = s.color
        p.strokeWidth = s.width
        if (s.pts.size == 1) {
            c.drawPoint(s.pts[0].x, s.pts[0].y, p)
        } else {
            val path = Path()
            path.moveTo(s.pts[0].x, s.pts[0].y)
            for (i in 1 until s.pts.size) path.lineTo(s.pts[i].x, s.pts[i].y)
            c.drawPath(path, p)
        }
    }
    val t = Paint(Paint.ANTI_ALIAS_FLAG)
    t.style = Paint.Style.FILL
    t.isFakeBoldText = true
    for (x in texts) {
        t.textSize = x.size
        t.color = x.color
        t.setShadowLayer(x.size * 0.08f, 0f, 0f, 0xCC000000.toInt())
        c.drawText(x.text, x.at.x, x.at.y, t)
    }
}

private fun render(src: Bitmap, strokes: List<PenStroke>, texts: List<TextItem>): Bitmap {
    val out = src.copy(Bitmap.Config.ARGB_8888, true)
    drawAll(Canvas(out), strokes, texts)
    return out
}

private suspend fun saveCopy(src: FileSource, e: FEntry, bmp: Bitmap): FEntry = withContext(Dispatchers.IO) {
    val ext = e.name.substringAfterLast('.', "").lowercase()
    val png = ext == "png"
    val outExt = if (png) "png" else "jpg"
    val bytes = ByteArrayOutputStream().also {
        bmp.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 95, it)
    }.toByteArray()
    val base = e.name.substringBeforeLast('.', e.name)
    val dir = parentOf(e.path) ?: throw SourceException("Cannot find the folder", 500)
    var n = 0
    var name: String
    var path: String
    while (true) {
        name = base + "_edited" + (if (n == 0) "" else "_$n") + "." + outExt
        path = joinPath(dir, name)
        val exists = try {
            src.stat(path) != null
        } catch (ex: Exception) {
            false
        }
        if (!exists) break
        n++
        if (n > 500) throw SourceException("Too many edited copies", 409)
    }
    val now = System.currentTimeMillis()
    src.write(path, bytes.size.toLong(), now, ByteArrayInputStream(bytes))
    FEntry(name, path, false, bytes.size.toLong(), now)
}

@Composable
private fun EBtn(label: String, selected: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Box(
        Modifier
            .clip(shape)
            .background(if (selected) Color(0xFF0A84FF) else Color(0x99000000))
            .kpNav(onClick, shape = shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Color.White, fontSize = 14.sp, fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal) }
}

@Composable
private fun Swatch(color: Int, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(Color(color))
            .border(if (selected) 3.dp else 1.dp, if (selected) Color(0xFF0A84FF) else Color.Gray, CircleShape)
            .kpNav(onClick, shape = CircleShape)
            .clickable(onClick = onClick),
    )
}

/** Full-screen editor drawn over the viewer. [onSaved] gets the new copy that was written next to the original. */
@Composable
fun ImageEditor(src: FileSource, e: FEntry, bmp: Bitmap, onClose: () -> Unit, onSaved: (FEntry) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val strokes = remember { mutableStateListOf<PenStroke>() }
    val texts = remember { mutableStateListOf<TextItem>() }
    var tool by remember { mutableStateOf(0) } // 0 pen, 1 text
    var color by remember { mutableIntStateOf(PALETTE[2]) }
    var level by remember { mutableIntStateOf(1) } // 0 small, 1 medium, 2 large
    var box by remember { mutableStateOf(IntSize.Zero) }
    var cur by remember { mutableStateOf<PenStroke?>(null) }
    var typeAt by remember { mutableStateOf<Offset?>(null) }
    var busy by remember { mutableStateOf(false) }
    var askClose by remember { mutableStateOf(false) }
    val hist = remember { mutableStateListOf<Int>() } // 0 = a stroke, 1 = a text, newest last

    val unit = maxOf(bmp.width, bmp.height) / 100f
    val penW = unit * floatArrayOf(0.5f, 1.0f, 2.2f)[level]
    val textS = unit * floatArrayOf(3f, 5f, 8f)[level]
    val dirty = strokes.isNotEmpty() || texts.isNotEmpty()

    fun close() {
        if (dirty) askClose = true else onClose()
    }
    BackHandler { close() }

    // bitmap <-> screen mapping for a picture shown "fit" inside the box
    val s = if (box.width > 0) minOf(box.width / bmp.width.toFloat(), box.height / bmp.height.toFloat()) else 1f
    val ox = (box.width - bmp.width * s) / 2f
    val oy = (box.height - bmp.height * s) / 2f
    val mapper = androidx.compose.runtime.rememberUpdatedState({ p: Offset -> Offset((p.x - ox) / s, (p.y - oy) / s) })
    fun toBmp(p: Offset) = mapper.value(p)

    Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures { } }) {
        ComposeCanvas(
            Modifier
                .fillMaxSize()
                .onSizeChanged { box = it }
                .pointerInput(tool, color, level) {
                    if (tool == 0) {
                        detectDragGestures(
                            onDragStart = { o ->
                                val st = PenStroke(color, penW)
                                st.pts.add(toBmp(o))
                                cur = st
                            },
                            onDrag = { ch, _ -> cur?.pts?.add(toBmp(ch.position)) },
                            onDragEnd = {
                                cur?.let {
                                    strokes.add(it)
                                    hist.add(0)
                                }
                                cur = null
                            },
                            onDragCancel = { cur = null },
                        )
                    }
                }
                .pointerInput(tool, color, level) {
                    detectTapGestures { o ->
                        if (tool == 0) {
                            val st = PenStroke(color, penW)
                            st.pts.add(toBmp(o))
                            strokes.add(st)
                            hist.add(0)
                        } else {
                            typeAt = toBmp(o)
                        }
                    }
                },
        ) {
            drawIntoCanvas { c ->
                val n = c.nativeCanvas
                n.save()
                n.translate(ox, oy)
                n.scale(s, s)
                n.drawBitmap(bmp, 0f, 0f, null)
                val all = cur?.let { strokes + it } ?: strokes.toList()
                drawAll(n, all, texts.toList())
                n.restore()
            }
        }

        // top: close / save / share without saving
        Row(
            Modifier.fillMaxWidth().background(Color(0x66000000)).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VBtn("✕", { close() })
            Box(Modifier.weight(1f)) { Text("Edit", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium) }
            EBtn(if (busy) "..." else "Save") {
                if (busy) return@EBtn
                busy = true
                scope.launch {
                    try {
                        val out = withContext(Dispatchers.Default) { render(bmp, strokes, texts) }
                        val ne = saveCopy(src, e, out)
                        toast("Saved as ${ne.name}")
                        onSaved(ne)
                    } catch (ex: Exception) {
                        toast("Cannot save: " + (ex.message ?: ex.toString()))
                    } finally {
                        busy = false
                    }
                }
            }
            EBtn("Share without save") {
                if (busy) return@EBtn
                busy = true
                scope.launch {
                    try {
                        val f = withContext(Dispatchers.IO) {
                            val out = render(bmp, strokes, texts)
                            val dir = File(ctx.cacheDir, "share")
                            dir.deleteRecursively()
                            dir.mkdirs()
                            val file = File(dir, "edited.jpg")
                            file.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                            file
                        }
                        shareLocalFile(ctx, f, "image/jpeg")
                    } catch (ex: Exception) {
                        toast("Cannot share: " + (ex.message ?: ex.toString()))
                    } finally {
                        busy = false
                    }
                }
            }
        }

        // bottom: tools
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0x66000000)).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                for (c in PALETTE) Swatch(c, c == color) { color = c }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                EBtn("Pen", tool == 0) { tool = 0 }
                EBtn("Text", tool == 1) { tool = 1 }
                EBtn("Size: " + listOf("S", "M", "L")[level]) { level = (level + 1) % 3 }
                EBtn("Undo") {
                    if (hist.isNotEmpty()) {
                        val last = hist.removeAt(hist.size - 1)
                        if (last == 1) {
                            if (texts.isNotEmpty()) texts.removeAt(texts.size - 1)
                        } else if (strokes.isNotEmpty()) {
                            strokes.removeAt(strokes.size - 1)
                        }
                    }
                }
                EBtn("Clear") {
                    strokes.clear()
                    texts.clear()
                    hist.clear()
                }
            }
            Text(
                if (tool == 0) "Draw with your finger" else "Tap the picture where the text should go",
                color = Color(0xFFB8C4D6),
                fontSize = 11.sp,
            )
        }
    }

    typeAt?.let { at ->
        TextPrompt(
            title = { Text("Text on the picture") },
            initial = "",
            confirmLabel = "Add",
            onDismiss = { typeAt = null },
            onConfirm = { t ->
                if (t.isNotBlank()) {
                    texts.add(TextItem(t, at, color, textS))
                    hist.add(1)
                }
                typeAt = null
            },
        )
    }
    if (askClose) {
        AlertDialog(
            onDismissRequest = { askClose = false },
            title = { Text("Throw away your changes?") },
            confirmButton = { TextButton(onClick = { askClose = false; onClose() }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { askClose = false }) { Text("Keep editing") } },
        )
    }
}
