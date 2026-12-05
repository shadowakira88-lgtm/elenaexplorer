package com.elena.explorer

import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/** Things a hardware key (D-pad, gamepad, keyboard, volume...) can do inside the explorer. */
enum class Act(val label: String) {
    CURSOR_UP("Move cursor up"),
    CURSOR_DOWN("Move cursor down"),
    OPEN("Open folder / file"),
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
        KeyEvent.KEYCODE_BUTTON_L1 to Act.COPY,
        KeyEvent.KEYCODE_BUTTON_R1 to Act.CUT,
        KeyEvent.KEYCODE_BUTTON_SELECT to Act.DELETE,
        KeyEvent.KEYCODE_BUTTON_START to Act.NEW_FOLDER,
    )

    fun load() {
        enabled.value = Prefs.keypadOn
        val s = Prefs.keymapJson
        map.value = if (s == null) defaults() else try {
            val j = JSONObject(s)
            val out = HashMap<Int, Act>()
            for (k in j.keys()) {
                val a = try {
                    Act.valueOf(j.getString(k))
                } catch (e: Exception) {
                    null
                }
                val code = k.toIntOrNull()
                if (a != null && code != null) out[code] = a
            }
            out
        } catch (e: Exception) {
            defaults()
        }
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

    fun name(code: Int): String =
        KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_").replace('_', ' ')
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

    fun handle(code: Int): Boolean {
        if (!KeyMap.enabled.value || !explorerActive || blocked) return false
        val act = KeyMap.map.value[code] ?: return false
        used.value = true
        events.tryEmit(act)
        return true
    }
}
