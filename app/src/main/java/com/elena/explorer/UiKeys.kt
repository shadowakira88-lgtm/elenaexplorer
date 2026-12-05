package com.elena.explorer

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** One line at the bottom of the explorer that tells keypad users which key does what. */
@Composable
fun KeyLegend() {
    val on by KeyMap.enabled.collectAsState()
    val map by KeyMap.map.collectAsState()
    if (!on) return
    fun keys(a: Act) = map.filterValues { it == a }.keys.take(2)
        .joinToString("/") { KeyMap.name(it).replace("DPAD ", "").replace("BUTTON ", "") }
    val items = listOf(
        Act.OPEN to "open (hold = menu)",
        Act.MENU to "menu",
        Act.GO_UP to "back",
        Act.SWITCH_PANE to "other pane",
        Act.SWITCH_DEVICE to "devices",
        Act.SELECT to "select",
    )
    val parts = items.mapNotNull { (a, t) ->
        val k = keys(a)
        if (k.isEmpty()) null else "$k = $t"
    }
    if (parts.isEmpty()) return
    Text(
        parts.joinToString("    "),
        fontSize = 10.sp,
        maxLines = 1,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}
