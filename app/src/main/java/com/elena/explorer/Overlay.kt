package com.elena.explorer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/*
 * Everything that normally pops up in its own window (dialogs, menus, the keyboard) is drawn here
 * inside the app's own composition instead. That is what lets it show up inside the VR view and be
 * mirrored to both eyes, and it keeps the system keyboard out of the way.
 */

class OverlayHost {
    class Layer(val content: State<@Composable () -> Unit>)

    val layers = mutableStateListOf<Layer>()
}

val LocalOverlayHost = staticCompositionLocalOf { OverlayHost() }

/** Shows [content] on top of the whole app for as long as this call stays in the composition. */
@Composable
fun Overlay(content: @Composable () -> Unit) {
    val host = LocalOverlayHost.current
    val latest = rememberUpdatedState(content)
    DisposableEffect(host) {
        val l = OverlayHost.Layer(latest)
        host.layers.add(l)
        onDispose { host.layers.remove(l) }
    }
}

@Composable
fun OverlayLayers() {
    val host = LocalOverlayHost.current
    host.layers.forEachIndexed { i, l ->
        key(l) {
            CompositionLocalProvider(LocalNavLayer provides i + 1) {
                val c = l.content.value
                c()
            }
        }
    }
}

/** While an overlay is open the explorer's key mapping is paused so D-pad / OK move the focus instead. */
@Composable
fun OverlayKeySync() {
    val count = LocalOverlayHost.current.layers.size
    SideEffect { KeyBus.blocked = count > 0 }
    LaunchedEffect(count) {
        delay(200)
        KNav.ensureCurrent()
    }
}

@Composable
fun ToastLayer() {
    val m by Toasts.msg.collectAsState()
    val s = m ?: return
    Box(Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp, bottom = 28.dp), contentAlignment = Alignment.BottomCenter) {
        Surface(shape = RoundedCornerShape(20.dp), color = Color(0xFF2B3D55), contentColor = Color.White, shadowElevation = 6.dp) {
            Text(s, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), fontSize = 14.sp, textAlign = TextAlign.Center)
        }
    }
}

/** Dark scrim + centred card. Tapping the scrim dismisses; focus starts inside the card. */
@Composable
fun DialogFrame(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val dismiss by rememberUpdatedState(onDismiss)
    val fr = remember { FocusRequester() }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.6f))
            .pointerInput(Unit) { detectTapGestures { dismiss() } },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .padding(10.dp)
                .fillMaxWidth()
                .widthIn(max = 420.dp)
                .heightIn(max = maxHeight - 20.dp)
                .pointerInput(Unit) { detectTapGestures { } }
                .focusRequester(fr)
                .focusGroup(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 6.dp,
        ) { content() }
    }
    LaunchedEffect(Unit) {
        delay(100)
        try {
            fr.requestFocus()
        } catch (e: Exception) {
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
) {
    BackHandler(onBack = onDismissRequest)
    Overlay {
        DialogFrame(onDismissRequest) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (title != null) {
                    ProvideTextStyle(TextStyle(fontSize = 18.sp, fontWeight = FontWeight.Medium)) { title() }
                }
                if (text != null) {
                    Box(Modifier.weight(1f, fill = false)) { text() }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    dismissButton?.invoke()
                    confirmButton()
                }
            }
        }
    }
}

/** A row that can be reached with the D-pad (highlighted when focused) and clicked with OK or touch. */
@Composable
fun FocusRow(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    var f by remember { mutableStateOf(false) }
    val prim = MaterialTheme.colorScheme.primary
    Row(
        modifier
            .fillMaxWidth()
            .kpNav(onClick, shape = RoundedCornerShape(4.dp))
            .onFocusChanged { f = it.isFocused }
            .background(if (f) prim.copy(alpha = 0.28f) else Color.Transparent)
            .then(if (f) Modifier.border(2.dp, prim) else Modifier)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
fun DropdownMenu(expanded: Boolean, onDismissRequest: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    if (expanded) {
        BackHandler(onBack = onDismissRequest)
        Overlay {
            DialogFrame(onDismissRequest) {
                Column(Modifier.padding(vertical = 8.dp).verticalScroll(rememberScrollState()), content = content)
            }
        }
    }
}

@Composable
fun DropdownMenuItem(text: @Composable () -> Unit, onClick: () -> Unit) {
    FocusRow(onClick) { text() }
}

// ---------------------------------------------------------------------------------------------
// In-app keyboard (no system keyboard anywhere in the app)
// ---------------------------------------------------------------------------------------------

@Composable
private fun Key(label: String, modifier: Modifier = Modifier, accent: Boolean = false, onClick: () -> Unit) {
    var hi by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    val cs = MaterialTheme.colorScheme
    Box(
        modifier
            .height(40.dp)
            .kpNav(onClick, shape = shape, onCur = { hi = it })
            .clip(shape)
            .background(
                when {
                    hi -> Color.White
                    accent -> cs.primary.copy(alpha = 0.35f)
                    else -> cs.surfaceVariant
                },
            )
            .then(if (hi) Modifier.border(3.dp, cs.primary, shape) else Modifier)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = if (label.length > 2) 12.sp else 16.sp,
            color = if (hi) Color.Black else cs.onSurface,
            fontWeight = if (hi) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
    }
}

@Composable
private fun KeyRow(keys: String, upper: Boolean, onKey: (String) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        keys.forEach { c ->
            val s = if (upper) c.uppercaseChar().toString() else c.toString()
            Key(s, Modifier.weight(1f)) { onKey(s) }
        }
    }
}

@Composable
private fun PromptBody(
    title: @Composable () -> Unit,
    initial: String,
    confirmLabel: String,
    numeric: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf(initial) }
    var cur by remember { mutableStateOf(initial.length) }
    var anchor by remember { mutableStateOf<Int?>(null) }
    var selMode by remember { mutableStateOf(false) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var shift by remember { mutableStateOf(false) }
    var sym by remember { mutableStateOf(false) }

    /** The highlighted part, or null when nothing is selected. */
    fun sel(): IntRange? {
        val a = anchor ?: return null
        val lo = minOf(a, cur).coerceIn(0, text.length)
        val hi = maxOf(a, cur).coerceIn(0, text.length)
        return if (hi > lo) lo until hi else null
    }

    fun insert(s: String) {
        val r = sel()
        if (r != null) {
            text = text.substring(0, r.first) + s + text.substring(r.last + 1)
            cur = r.first + s.length
        } else {
            text = text.substring(0, cur) + s + text.substring(cur)
            cur += s.length
        }
        anchor = null
        selMode = false
    }

    fun back() {
        val r = sel()
        if (r != null) {
            text = text.removeRange(r.first, r.last + 1)
            cur = r.first
        } else if (cur > 0) {
            text = text.removeRange(cur - 1, cur)
            cur--
        }
        anchor = null
        selMode = false
    }

    fun move(d: Int) {
        if (selMode) {
            if (anchor == null) anchor = cur
            cur = (cur + d).coerceIn(0, text.length)
        } else {
            val r = sel()
            cur = if (r != null) (if (d < 0) r.first else r.last + 1) else (cur + d).coerceIn(0, text.length)
            anchor = null
        }
    }

    /** Offset in the text under a touch point (the cursor mark is not part of the text). */
    fun offsetAt(pos: androidx.compose.ui.geometry.Offset): Int {
        val l = layout ?: return cur
        val o = l.getOffsetForPosition(pos)
        val raw = if (sel() == null && o > cur) o - 1 else o
        return raw.coerceIn(0, text.length)
    }

    fun wordAt(o: Int): IntRange? {
        if (text.isEmpty()) return null
        var i = o.coerceIn(0, text.length - 1)
        if (text[i].isWhitespace() && i > 0 && !text[i - 1].isWhitespace()) i--
        if (text[i].isWhitespace()) return null
        var a = i
        var b = i
        while (a > 0 && !text[a - 1].isWhitespace()) a--
        while (b < text.length - 1 && !text[b + 1].isWhitespace()) b++
        return a..b
    }

    fun copy() {
        if (text.isEmpty()) {
            toast("Nothing to copy")
            return
        }
        val r = sel()
        val part = if (r != null) text.substring(r.first, r.last + 1) else text
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Shadow Explorer", part))
        toast(if (r != null) "Copied selection" else "Copied all")
    }

    DialogFrame(onDismiss) {
        Column(
            Modifier.padding(10.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ProvideTextStyle(TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)) {
                title()
            }
            val hl = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
            val shown = remember(text, cur, anchor) {
                val r = sel()
                buildAnnotatedString {
                    if (r != null) {
                        append(text.substring(0, r.first))
                        withStyle(SpanStyle(background = hl)) { append(text.substring(r.first, r.last + 1)) }
                        append(text.substring(r.last + 1))
                    } else {
                        append(text.substring(0, cur) + "▏" + text.substring(cur))
                    }
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp, max = 90.dp)
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(8.dp))
                    .padding(8.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    shown,
                    fontSize = 15.sp,
                    onTextLayout = { layout = it },
                    modifier = Modifier
                        .pointerInput(text) {
                            detectTapGestures(
                                onTap = { pos ->
                                    cur = offsetAt(pos)
                                    anchor = null
                                    selMode = false
                                },
                                onDoubleTap = { pos ->
                                    val w = wordAt(offsetAt(pos))
                                    if (w != null) {
                                        anchor = w.first
                                        cur = w.last + 1
                                    }
                                },
                            )
                        }
                        .pointerInput(text) {
                            // press and hold selects the word, keep dragging to stretch the selection
                            detectDragGesturesAfterLongPress(
                                onDragStart = { pos ->
                                    val w = wordAt(offsetAt(pos))
                                    if (w != null) {
                                        anchor = w.first
                                        cur = w.last + 1
                                    } else {
                                        anchor = offsetAt(pos)
                                        cur = anchor ?: 0
                                    }
                                },
                                onDrag = { change, _ ->
                                    cur = offsetAt(change.position)
                                },
                            )
                        },
                )
            }
            if (numeric) {
                KeyRow("1234567890", false) { insert(it) }
            } else if (!sym) {
                KeyRow("1234567890", false) { insert(it) }
                KeyRow("qwertyuiop", shift) { insert(it); shift = false }
                KeyRow("asdfghjkl", shift) { insert(it); shift = false }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    Key(if (shift) "ABC" else "abc", Modifier.weight(1.4f), accent = shift) { shift = !shift }
                    "zxcvbnm".forEach { c ->
                        val s = if (shift) c.uppercaseChar().toString() else c.toString()
                        Key(s, Modifier.weight(1f)) { insert(s); shift = false }
                    }
                    Key("⌫", Modifier.weight(1.4f)) { back() }
                }
            } else {
                KeyRow("1234567890", false) { insert(it) }
                KeyRow("@#$%&*+=/", false) { insert(it) }
                KeyRow("()[]{}<>~^", false) { insert(it) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    "!?:;'\"-_,.".forEach { c -> Key(c.toString(), Modifier.weight(1f)) { insert(c.toString()) } }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                if (!numeric) Key(if (sym) "abc" else "?123", Modifier.weight(1.4f)) { sym = !sym }
                Key("◀", Modifier.weight(1f)) { move(-1) }
                Key("Sel", Modifier.weight(1.1f), accent = selMode) {
                    selMode = !selMode
                    if (selMode && anchor == null) anchor = cur
                    if (!selMode && sel() == null) anchor = null
                }
                if (!numeric) Key("space", Modifier.weight(1.8f)) { insert(" ") }
                Key("▶", Modifier.weight(1f)) { move(1) }
                if (!numeric) {
                    Key(".", Modifier.weight(1f)) { insert(".") }
                } else {
                    Key("⌫", Modifier.weight(1.4f)) { back() }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Key("Cancel", Modifier.weight(1f)) { onDismiss() }
                Key("Clear", Modifier.weight(1f)) {
                    text = ""
                    cur = 0
                    anchor = null
                    selMode = false
                }
                Key("All", Modifier.weight(0.8f)) {
                    anchor = 0
                    cur = text.length
                }
                Key("Copy", Modifier.weight(1f)) { copy() }
                Key("Paste", Modifier.weight(1f)) {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val t = cm.primaryClip?.getItemAt(0)?.text?.toString()
                    if (t.isNullOrEmpty()) toast("Clipboard is empty") else insert(if (numeric) t.filter { it.isDigit() } else t)
                }
                Key(confirmLabel, Modifier.weight(1.2f), accent = true) { onConfirm(text) }
            }
        }
    }
}

/** Asks for a line of text with the in-app keyboard. */
@Composable
fun TextPrompt(
    title: @Composable () -> Unit,
    initial: String,
    confirmLabel: String = "OK",
    numeric: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    BackHandler(onBack = onDismiss)
    Overlay { PromptBody(title, initial, confirmLabel, numeric, onDismiss, onConfirm) }
}

/**
 * Looks like a text box but never opens the system keyboard: touching it (or pressing OK on it)
 * opens the in-app keyboard.
 */
@Composable
fun OutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    singleLine: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = Int.MAX_VALUE,
    numeric: Boolean = false,
) {
    var open by remember { mutableStateOf(false) }
    var f by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    val cs = MaterialTheme.colorScheme
    Column(modifier) {
        Box(
            Modifier
                .fillMaxWidth()
                .kpNav({ open = true }, shape = shape)
                .onFocusChanged { f = it.isFocused }
                .clip(shape)
                .border(if (f) 2.dp else 1.dp, if (f) cs.primary else cs.outline, shape)
                .clickable { open = true }
                .padding(12.dp),
        ) {
            Column(Modifier.heightIn(min = (minLines * 20).dp)) {
                if (label != null) {
                    ProvideTextStyle(TextStyle(fontSize = 12.sp, color = cs.primary)) { label() }
                }
                Text(
                    if (value.isEmpty()) "Tap to type" else value,
                    fontSize = 15.sp,
                    maxLines = if (singleLine) 1 else maxLines,
                    overflow = TextOverflow.Ellipsis,
                    color = if (value.isEmpty()) cs.onSurfaceVariant else cs.onSurface,
                )
            }
        }
        if (supportingText != null) {
            Box(Modifier.padding(start = 12.dp, top = 2.dp)) {
                ProvideTextStyle(TextStyle(fontSize = 12.sp, color = cs.onSurfaceVariant)) { supportingText() }
            }
        }
    }
    if (open) {
        TextPrompt(
            title = { if (label != null) label() else Text("Edit") },
            initial = value,
            numeric = numeric,
            onDismiss = { open = false },
            onConfirm = {
                open = false
                onValueChange(it)
            },
        )
    }
}
