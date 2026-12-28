@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.elena.explorer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/*
 * Keypad navigation for every screen. Every button, switch, list row and keyboard key registers itself here
 * (see kpNav). Up / Down / Left / Right pick the nearest item in that direction, OK presses it, and the chosen
 * item gets a thick white frame. Dialogs sit on a higher "layer", so while one is open only its items can be reached.
 * This does not depend on the system focus, so it works the same with any keypad.
 */
object KNav {
    class Item(val id: Int) {
        var layer = 0
        var rect = Rect.Zero
        var enabled = true
        var onClick: () -> Unit = {}
        var bring: suspend () -> Unit = {}
        var onDir: ((Int) -> Boolean)? = null
    }

    private val items = ArrayList<Item>()
    private var nextId = 1

    /** The highlighted item, or -1. */
    var current by mutableStateOf(-1)

    /** True once a keypad key was used (hidden again when the screen is touched). */
    var active by mutableStateOf(false)

    fun newItem() = Item(nextId++)

    fun add(i: Item) {
        items.add(i)
    }

    fun remove(i: Item) {
        items.remove(i)
        if (current == i.id) current = -1
    }

    fun dirOf(code: Int): Int = when (code) {
        android.view.KeyEvent.KEYCODE_DPAD_UP -> 0
        android.view.KeyEvent.KEYCODE_DPAD_DOWN -> 1
        android.view.KeyEvent.KEYCODE_DPAD_LEFT -> 2
        else -> 3
    }

    /** True when [layer] is the front-most layer (no dialog or menu is open above it). */
    fun isTopLayer(layer: Int): Boolean = (items.filter { usable(it) }.maxOfOrNull { it.layer } ?: layer) <= layer

    private fun usable(i: Item) = i.enabled && i.rect.width > 0f && i.rect.height > 0f

    private fun candidates(): List<Item> {
        val top = items.filter { usable(it) }.maxOfOrNull { it.layer } ?: return emptyList()
        return items.filter { usable(it) && it.layer == top }
    }

    private fun first(c: List<Item>): Item =
        c.minWithOrNull(compareBy<Item>({ it.rect.top }, { it.rect.left }))!!

    private fun select(i: Item) {
        current = i.id
        appScope.launch {
            try {
                i.bring()
            } catch (e: Exception) {
            }
        }
    }

    /** Called when a screen or dialog appears: pick a first item (only for keypad users). */
    fun ensureCurrent() {
        if (!active) return
        val c = candidates()
        if (c.isEmpty() || c.any { it.id == current }) return
        select(first(c))
    }

    /** dir: 0 up, 1 down, 2 left, 3 right. */
    fun move(dir: Int) {
        active = true
        val c = candidates()
        if (c.isEmpty()) return
        val cur = c.firstOrNull { it.id == current }
        if (cur == null) {
            select(first(c))
            return
        }
        if (cur.onDir?.invoke(dir) == true) return
        val cx = cur.rect.center.x
        val cy = cur.rect.center.y
        // Prefer what is straight ahead: for up/down an item that overlaps this one horizontally,
        // for left/right one that overlaps vertically. Only when nothing is straight ahead, look at the diagonals.
        var best: Item? = null
        var bestScore = Float.MAX_VALUE
        var bestAhead: Item? = null
        var bestAheadScore = Float.MAX_VALUE
        for (o in c) {
            if (o === cur) continue
            val dx = o.rect.center.x - cx
            val dy = o.rect.center.y - cy
            val primary = when (dir) {
                0 -> -dy
                1 -> dy
                2 -> -dx
                else -> dx
            }
            if (primary <= 2f) continue
            val secondary = if (dir < 2) Math.abs(dx) else Math.abs(dy)
            val ahead = if (dir < 2) {
                o.rect.left < cur.rect.right - 2f && o.rect.right > cur.rect.left + 2f
            } else {
                o.rect.top < cur.rect.bottom - 2f && o.rect.bottom > cur.rect.top + 2f
            }
            if (ahead) {
                val s = primary * 3f + secondary
                if (s < bestAheadScore) {
                    bestAheadScore = s
                    bestAhead = o
                }
            }
            val score = primary + 2f * secondary
            if (score < bestScore) {
                bestScore = score
                best = o
            }
        }
        (bestAhead ?: best)?.let { select(it) }
    }

    fun confirm() {
        active = true
        val c = candidates()
        val cur = c.firstOrNull { it.id == current }
        if (cur == null) {
            if (c.isNotEmpty()) select(first(c))
            return
        }
        cur.onClick()
    }
}

val LocalNavLayer = compositionLocalOf { 0 }

/** Makes an element reachable with the keypad. Put it on buttons, switches, rows and keys. */
@Composable
fun Modifier.kpNav(
    onClick: () -> Unit,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(12.dp),
    onDir: ((Int) -> Boolean)? = null,
    onCur: ((Boolean) -> Unit)? = null,
    claim: Boolean = false,
): Modifier {
    val layer = LocalNavLayer.current
    val item = remember { KNav.newItem() }
    val latest by rememberUpdatedState(onClick)
    item.layer = layer
    item.enabled = enabled
    item.onClick = { latest() }
    val latestDir by rememberUpdatedState(onDir)
    item.onDir = if (onDir == null) null else { d -> latestDir?.invoke(d) ?: false }
    val bring = remember { BringIntoViewRequester() }
    item.bring = { bring.bringIntoView() }
    DisposableEffect(item) {
        KNav.add(item)
        onDispose { KNav.remove(item) }
    }
    val cur = KNav.active && KNav.current == item.id
    val prim = MaterialTheme.colorScheme.primary
    // A widget that draws its own highlight (the keyboard keys) asks to be told instead.
    if (onCur != null) {
        val latestCur by rememberUpdatedState(onCur)
        SideEffect { latestCur(cur) }
    }
    // The Explorer's file cursor keeps the keypad highlight on its row, so leaving it upwards starts from there.
    if (claim) {
        SideEffect {
            if (!KeyBus.toolbar && KNav.current != item.id && KNav.isTopLayer(item.layer)) KNav.current = item.id
        }
    }
    return this
        .bringIntoViewRequester(bring)
        .onGloballyPositioned { item.rect = Rect(it.positionInRoot(), androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }
        .then(
            if (cur && onCur == null) Modifier.background(prim.copy(alpha = 0.30f), shape).border(3.dp, Color.White, shape) else Modifier,
        )
}

// Same names as the Material widgets, so every button in the app becomes keypad-reachable.

@Composable
fun Button(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    androidx.compose.material3.Button(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.kpNav(onClick, enabled, RoundedCornerShape(10.dp)),
        enabled = enabled,
        content = content,
    )
}

@Composable
fun OutlinedButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    androidx.compose.material3.OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.kpNav(onClick, enabled, RoundedCornerShape(10.dp)),
        enabled = enabled,
        content = content,
    )
}

@Composable
fun TextButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    androidx.compose.material3.TextButton(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.kpNav(onClick, enabled, RoundedCornerShape(10.dp)),
        enabled = enabled,
        content = content,
    )
}

@Composable
fun Switch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier, enabled: Boolean = true) {
    androidx.compose.material3.Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier.kpNav({ onCheckedChange?.invoke(!checked) }, enabled, RoundedCornerShape(16.dp)),
        enabled = enabled,
        colors = androidx.compose.material3.SwitchDefaults.colors(
            checkedThumbColor = androidx.compose.ui.graphics.Color(0xFF131415),
            checkedTrackColor = androidx.compose.ui.graphics.Color(0xFF7EE2A0),
            checkedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
            uncheckedThumbColor = androidx.compose.ui.graphics.Color(0xFFC9C9C5),
            uncheckedTrackColor = androidx.compose.ui.graphics.Color(0x24FFFFFF),
            uncheckedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
        ),
    )
}
