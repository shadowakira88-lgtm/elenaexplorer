package com.elena.explorer

import android.view.KeyEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Keys that move around the whole app. A keypad may send any key codes, so the user teaches the app which
 * of its keys are Up / Down / Left / Right / OK / Back / Menu (same idea as in ElenaKodi).
 */
enum class NavAct(val label: String, val target: Int) {
    UP("Up", KeyEvent.KEYCODE_DPAD_UP),
    DOWN("Down", KeyEvent.KEYCODE_DPAD_DOWN),
    LEFT("Left", KeyEvent.KEYCODE_DPAD_LEFT),
    RIGHT("Right", KeyEvent.KEYCODE_DPAD_RIGHT),
    CONFIRM("OK / Confirm (hold = actions menu)", KeyEvent.KEYCODE_DPAD_CENTER),
    BACK("Back", KeyEvent.KEYCODE_BACK),
    MENU("Menu (actions menu in the explorer)", KeyEvent.KEYCODE_MENU),
}

object NavMap {
    /** Bumped on every change so screens redraw. */
    val rev = MutableStateFlow(0)

    fun actionFor(code: Int): NavAct? {
        if (code <= 0) return null
        return NavAct.values().firstOrNull { Prefs.navKey(it.name) == code }
    }

    fun set(a: NavAct, code: Int) {
        for (o in NavAct.values()) if (o != a && Prefs.navKey(o.name) == code) Prefs.clearNavKey(o.name)
        Prefs.setNavKey(a.name, code)
        rev.value++
    }

    fun clear(a: NavAct) {
        Prefs.clearNavKey(a.name)
        rev.value++
    }

    fun resetAll() {
        for (a in NavAct.values()) Prefs.clearNavKey(a.name)
        rev.value++
    }

    fun name(a: NavAct): String {
        val c = Prefs.navKey(a.name)
        return if (c > 0) KeyMap.name(c) else "default"
    }
}

/** Asks for each navigation key in turn: "press the key you want for Up", ... */
@Composable
fun NavWizard(onClose: () -> Unit) {
    var step by remember { mutableStateOf(0) }
    var last by remember { mutableStateOf("") }
    val acts = NavAct.values()
    val act = acts.getOrNull(step)
    if (act == null) {
        AlertDialog(
            onDismissRequest = onClose,
            title = { Text("Keypad is ready") },
            text = { Text("Try your keys now: Up and Down move, OK presses, Back goes back. You can change any key later in Settings > Navigation keys.") },
            confirmButton = { TextButton(onClick = onClose) { Text("Done") } },
        )
        return
    }
    DisposableEffect(step) {
        KeyBus.capture = { code ->
            if (code == KeyEvent.KEYCODE_BACK) {
                // The system Back key: for the "Back" step it simply means "keep it"; otherwise it cancels.
                if (act == NavAct.BACK) step++ else onClose()
            } else {
                NavMap.set(act, code)
                last = KeyMap.name(code)
                step++
            }
        }
        onDispose { KeyBus.capture = null }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Keypad setup ${step + 1} / ${acts.size}") },
        text = {
            Column {
                Text("Press the key on your keypad for:", fontSize = 14.sp)
                Text(act.label, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                Text("Now: ${NavMap.name(act)}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (last.isNotEmpty()) Text("Last key received: $last", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (act == NavAct.BACK) {
                    Text("If your keypad's Back key already works, just press it (or tap Skip).", fontSize = 12.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = { step++ }) { Text("Skip") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

/** Settings section: see / change every navigation key, or run the guided setup. */
@Composable
fun NavKeysCard() {
    val rev by NavMap.rev.collectAsState()
    var wizard by remember { mutableStateOf(false) }
    var assigning by remember { mutableStateOf<NavAct?>(null) }
    SectionCard("Navigation keys (work everywhere)") {
        Text(
            "Tell the app which keys of your keypad are Up, Down, Left, Right, OK, Back and Menu. " +
                "Then Home, Settings, dialogs, the keyboard and the explorer can all be used with them.",
            fontSize = 13.sp,
        )
        Button(onClick = { wizard = true }, modifier = Modifier.fillMaxWidth()) { Text("Guided setup (press each key)") }
        NavAct.values().forEach { a ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(a.label, fontSize = 14.sp)
                    // rev is read here so the text refreshes after a change
                    Text(
                        if (rev >= 0) NavMap.name(a) else "",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = { assigning = a }) { Text("Set") }
                TextButton(onClick = { NavMap.clear(a) }) { Text("Clear") }
            }
        }
        OutlinedButton(onClick = { NavMap.resetAll() }, modifier = Modifier.fillMaxWidth()) { Text("Reset navigation keys") }
    }
    if (wizard) NavWizard { wizard = false }
    assigning?.let { a ->
        DisposableEffect(a) {
            KeyBus.capture = { code ->
                if (code != KeyEvent.KEYCODE_BACK) {
                    NavMap.set(a, code)
                    toast("${KeyMap.name(code)} = ${a.label}")
                }
                assigning = null
            }
            onDispose { KeyBus.capture = null }
        }
        AlertDialog(
            onDismissRequest = { assigning = null },
            title = { Text(a.label) },
            text = { Text("Press the key you want to use. Press Back to cancel.") },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { assigning = null }) { Text("Cancel") } },
        )
    }
}
