package com.elena.explorer

import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/** Things a hardware key (D-pad, gamepad, keyboard, volume...) can do inside the explorer. */
enum class Act(val label: String) {
    CURSOR_UP("Move cursor up"),
    CURSOR_DOWN("Move cursor down"),
    OPEN("Open folder / file (hold = actions menu)"),
    MENU("Actions menu (copy, cut, rename, delete...)"),
    GO_UP("Go to parent folder"),
    SELECT("Select / unselect item"),
    SELECT_ALL("Select all"),
    SWITCH_PANE("Switch pane"),
    SWITCH_DEVICE("Switch device (list of online devices)"),
    TOGGLE_PANES("Show 1 or 2 panes"),
    COPY("Copy"),
    CUT("Cut"),
    PASTE("Paste here"),
    COPY_OTHER("Copy to other pane"),
    MOVE_OTHER("Move to other pane"),
    RENAME("Rename"),
    DELETE("Delete"),
    NEW_FOLDER("New folder"),
    REFRESH("Refresh"),
}

object KeyMap {
    /**
     * Some keypads send their D-pad / sticks as motion axes, not as keys. The app turns each axis direction
     * into a pseudo key code: AXIS_BASE + axis * 2 (+1 for the positive direction).
     */
    const val AXIS_BASE = 1000

    val enabled = MutableStateFlow(true)
    val map = MutableStateFlow<Map<Int, Act>>(emptyMap())

    fun defaults(): Map<Int, Act> = mapOf(
        KeyEvent.KEYCODE_DPAD_UP to Act.CURSOR_UP,
        KeyEvent.KEYCODE_DPAD_DOWN to Act.CURSOR_DOWN,
        KeyEvent.KEYCODE_DPAD_CENTER to Act.OPEN,
        KeyEvent.KEYCODE_ENTER to Act.OPEN,
        KeyEvent.KEYCODE_BUTTON_A to Act.OPEN,
        KeyEvent.KEYCODE_DPAD_LEFT to Act.GO_UP,
        KeyEvent.KEYCODE_BUTTON_B to Act.GO_UP,
        KeyEvent.KEYCODE_DPAD_RIGHT to Act.SWITCH_PANE,
        KeyEvent.KEYCODE_BUTTON_X to Act.SELECT,
        KeyEvent.KEYCODE_BUTTON_Y to Act.PASTE,
        KeyEvent.KEYCODE_BUTTON_L2 to Act.SWITCH_DEVICE,
        KeyEvent.KEYCODE_MENU to Act.MENU,
        KeyEvent.KEYCODE_BUTTON_MODE to Act.MENU,
        KeyEvent.KEYCODE_BUTTON_THUMBR to Act.MENU,
        KeyEvent.KEYCODE_BUTTON_L1 to Act.COPY,
        KeyEvent.KEYCODE_BUTTON_R1 to Act.CUT,
        KeyEvent.KEYCODE_BUTTON_SELECT to Act.DELETE,
        KeyEvent.KEYCODE_BUTTON_START to Act.NEW_FOLDER,
    )

    fun load() {
        enabled.value = Prefs.keypadOn
        val s = Prefs.keymapJson
        var m: Map<Int, Act> = if (s == null) defaults() else try {
            val j = JSONObject(s)
            val out = HashMap<Int, Act>()
            for (key in j.keys()) {
                val a = try {
                    Act.valueOf(j.getString(key))
                } catch (e: Exception) {
                    null
                }
                val code = key.toIntOrNull()
                if (a != null && code != null) out[code] = a
            }
            out
        } catch (e: Exception) {
            defaults()
        }
        // Older saved maps do not know the newer actions: give them their default keys once.
        if (Prefs.keymapVer < 2) {
            val out = LinkedHashMap(m)
            val d = defaults()
            for (act in listOf(Act.MENU, Act.SWITCH_DEVICE)) {
                if (out.values.none { it == act }) {
                    d.filterValues { it == act }.keys.forEach { code -> if (code !in out) out[code] = act }
                }
            }
            m = out
            if (s != null) {
                val j = JSONObject()
                for ((code, act) in m) j.put(code.toString(), act.name)
                Prefs.keymapJson = j.toString()
            }
            Prefs.keymapVer = 2
        }
        map.value = m
    }

    private fun save(m: Map<Int, Act>) {
        val j = JSONObject()
        for ((k, v) in m) j.put(k.toString(), v.name)
        Prefs.keymapJson = j.toString()
        map.value = m
    }

    fun setEnabled(on: Boolean) {
        Prefs.keypadOn = on
        enabled.value = on
    }

    /** Binds [code] to [act]; one key does one thing, so any older use of the key is dropped. */
    fun bind(act: Act, code: Int) {
        val m = LinkedHashMap(map.value)
        m[code] = act
        save(m)
    }

    fun clear(act: Act) {
        save(map.value.filterValues { it != act })
    }

    fun reset() {
        save(defaults())
    }

    fun keysFor(act: Act): List<String> =
        map.value.filterValues { it == act }.keys.map { name(it) }

    fun name(code: Int): String {
        if (code >= AXIS_BASE) {
            val axis = (code - AXIS_BASE) / 2
            val pos = (code - AXIS_BASE) % 2 == 1
            return "AXIS " + android.view.MotionEvent.axisToString(axis).removePrefix("AXIS_").replace('_', ' ') +
                if (pos) " +" else " -"
        }
        return KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_").replace('_', ' ')
    }
}

/** Connects the activity's key events to the explorer screen. */
object KeyBus {
    val events = MutableSharedFlow<Act>(extraBufferCapacity = 32)

    @Volatile
    var explorerActive = false

    /** True while a dialog or menu is open - then the system handles keys (focus, OK, ...). */
    @Volatile
    var blocked = false

    /** Set while the Settings screen is waiting for the user to press a key to assign. */
    @Volatile
    var capture: ((Int) -> Unit)? = null

    /** Becomes true once a mapped key was used, so the cursor highlight only shows for keypad users. */
    val used = MutableStateFlow(false)

    private var pendingOpen = -1

    /** True while the keypad is on the Explorer's top buttons (Up, Refresh, Sort...) instead of the file cursor. */
    @Volatile
    var toolbar = false

    private fun active() = KeyMap.enabled.value && explorerActive && !blocked && !toolbar

    /**
     * A key went down. The OPEN key waits for the key to come up: a short press opens, holding it
     * (the first key repeat) opens the actions menu instead - so a keypad with only D-pad + OK can do everything.
     */
    fun handleDown(code: Int, repeat: Int): Boolean {
        if (!active()) {
            pendingOpen = -1
            return false
        }
        val act = KeyMap.map.value[code] ?: return false
        used.value = true
        if (act == Act.OPEN) {
            if (repeat == 0) {
                pendingOpen = code
            } else if (repeat == 1 && pendingOpen == code) {
                pendingOpen = -1
                events.tryEmit(Act.MENU)
            }
            return true
        }
        events.tryEmit(act)
        return true
    }

    fun handleUp(code: Int): Boolean {
        if (pendingOpen == code) {
            pendingOpen = -1
            if (active()) events.tryEmit(Act.OPEN)
            return true
        }
        return false
    }

    /** Fires an explorer action directly (used by the Menu navigation key). */
    fun emit(act: Act): Boolean {
        if (!active()) return false
        used.value = true
        events.tryEmit(act)
        return true
    }

    /** A direction that came from a stick / hat (no key-up): act immediately. */
    fun press(code: Int): Boolean {
        if (!active()) return false
        val act = KeyMap.map.value[code] ?: return false
        used.value = true
        events.tryEmit(act)
        return true
    }
}

/** Moves the on-screen focus (Home, Settings, dialogs, keyboard) for sticks / hats. */
object UiNav {
    @Volatile
    var focus: androidx.compose.ui.focus.FocusManager? = null

    fun move(code: Int) {
        val f = focus ?: return
        val d = when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> androidx.compose.ui.focus.FocusDirection.Up
            KeyEvent.KEYCODE_DPAD_DOWN -> androidx.compose.ui.focus.FocusDirection.Down
            KeyEvent.KEYCODE_DPAD_LEFT -> androidx.compose.ui.focus.FocusDirection.Left
            else -> androidx.compose.ui.focus.FocusDirection.Right
        }
        if (!f.moveFocus(d)) f.moveFocus(androidx.compose.ui.focus.FocusDirection.Next)
    }
}
