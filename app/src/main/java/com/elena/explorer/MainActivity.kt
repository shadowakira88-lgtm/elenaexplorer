package com.elena.explorer

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowInsetsCompat
import android.app.Activity
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.view.WindowManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import kotlinx.coroutines.delay
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.MutableStateFlow

/** Is the app's screen open right now? (used by the "only run in background for downloads" battery saver) */
object AppFg {
    val on = MutableStateFlow(false)
}

object UiBus {
    /** Bumped every time the app comes to the foreground, so screens re-check permissions. */
    val resume = MutableStateFlow(0)
}

object Perm {
    /** Shows the "allow with ADB" help (boxes and TVs often have no All files access screen). */
    val adbHelp = kotlinx.coroutines.flow.MutableStateFlow(false)

    fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= 30 && !BuildConfig.LEGACY) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(App.instance, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    fun requestAllFiles(ctx: Context) {
        if (Build.VERSION.SDK_INT < 30 || BuildConfig.LEGACY) {
            var c: Context? = ctx
            while (c is android.content.ContextWrapper && c !is android.app.Activity) c = c.baseContext
            (c as? android.app.Activity)?.requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1,
            )
            return
        }
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) {
            try {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (x: Exception) {
                adbHelp.value = true
            }
        }
    }

    fun requestBatteryExemption(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: Exception) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (x: Exception) {
                toast("Open Settings > Battery and set Shadow Explorer to Unrestricted")
            }
        }
    }
}

sealed class Screen {
    object Home : Screen()
    object Explorer : Screen()
    object Settings : Screen()
    object MyCode : Screen()
    object AddDevice : Screen()
    data class Apps(val peerId: String) : Screen()
    data class Gallery(val sourceId: String, val folder: Album? = null) : Screen()
    data class Downloads(val peerId: String) : Screen()
    object Sync : Screen()
    data class Rc(val peerId: String) : Screen()
}

class MainActivity : ComponentActivity() {
    companion object {
        @Volatile
        var inst: MainActivity? = null

        @Volatile
        var foreground = false
    }

    private val rcLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        val d = r.data
        if (r.resultCode == RESULT_OK && d != null) {
            val i = Intent(this, RcService::class.java).putExtra("code", r.resultCode).putExtra("data", d)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        }
        if (rcAutoLaunch) {
            rcAutoLaunch = false
            moveTaskToBack(true) // it was opened only to start the screen share
        }
    }

    /** Android's own "Start now" dialog: the owner decides to share the screen. */
    private var rcAutoLaunch = false

    fun askRc() {
        try {
            rcLauncher.launch(getSystemService(android.media.projection.MediaProjectionManager::class.java).createScreenCaptureIntent())
        } catch (e: Exception) {
            toast("This device cannot share its screen")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        inst = this
        if (intent?.getBooleanExtra("rc_ask", false) == true) {
            rcAutoLaunch = intent.getBooleanExtra("rc_auto", false)
            window.decorView.post { askRc() }
        }
        if (Build.VERSION.SDK_INT < 30 || BuildConfig.LEGACY) {
            requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1,
            )
        } else if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        try {
            ExplorerService.start(this)
        } catch (e: Exception) {
        }
        Incoming.handle(intent)
        ExternalView.handle(intent)
        setContent { ElenaTheme { Root() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("rc_ask", false)) {
            rcAutoLaunch = intent.getBooleanExtra("rc_auto", false)
            askRc()
        }
        Incoming.handle(intent)
        ExternalView.handle(intent)
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private var axisKey = 0
    private var lastDpadAt = 0L
    private val axisPrev = FloatArray(64) { Float.NaN }
    private val axisRepeater = object : Runnable {
        override fun run() {
            if (axisKey != 0 && repeatable(axisKey)) {
                fireNav(axisKey)
                uiHandler.postDelayed(this, 120)
            }
        }
    }

    private fun repeatable(code: Int): Boolean {
        val na = NavMap.actionFor(code) ?: return true
        return na != NavAct.BACK && na != NavAct.MENU && na != NavAct.CONFIRM
    }

    private fun sendClick() {
        val t = android.os.SystemClock.uptimeMillis()
        super.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0))
        super.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0))
    }

    /** A direction / button that came as a motion axis (no key-down / key-up): act at once. */
    private fun fireNav(code: Int) {
        if (code < KeyMap.AXIS_BASE && android.os.SystemClock.uptimeMillis() - lastDpadAt < 400) return
        val na = NavMap.actionFor(code)
        var c = code
        if (na != null) {
            when (na) {
                NavAct.BACK -> {
                    onBackPressedDispatcher.onBackPressed()
                    return
                }
                NavAct.MENU -> {
                    KeyBus.emit(Act.MENU)
                    return
                }
                else -> c = na.target
            }
        }
        if (KeyBus.press(c)) return
        when (c) {
            KeyEvent.KEYCODE_DPAD_CENTER -> KNav.confirm()
            in 19..22 -> KNav.move(KNav.dirOf(c))
        }
    }

    /** Which axis direction the user taught the app (Navigation keys / Keypad mapping) is held right now. */
    private fun taughtAxisCode(ev: MotionEvent): Int {
        val codes = HashSet<Int>()
        for (a in NavAct.values()) {
            val c = Prefs.navKey(a.name)
            if (c >= KeyMap.AXIS_BASE) codes += c
        }
        for (c in KeyMap.map.value.keys) if (c >= KeyMap.AXIS_BASE) codes += c
        var bestV = 0f
        var best = 0
        for (c in codes) {
            val axis = (c - KeyMap.AXIS_BASE) / 2
            val sign = if ((c - KeyMap.AXIS_BASE) % 2 == 1) 1f else -1f
            val v = ev.getAxisValue(axis) * sign
            if (v >= 0.6f && v > bestV) {
                bestV = v
                best = c
            }
        }
        return best
    }

    /** While a setup dialog waits for a key: the axis that just moved to a pressed position, as a pseudo key code. */
    private fun capturedAxisCode(ev: MotionEvent): Int {
        val dev = ev.device ?: return 0
        var best = 0
        var bestMag = 0f
        for (r in dev.motionRanges) {
            val ax = r.axis
            if (ax !in 0..63) continue
            val v = ev.getAxisValue(ax)
            var p = axisPrev[ax]
            if (p.isNaN()) p = if (ax == 0 || ax == 1 || ax == 15 || ax == 16) 0f else v
            axisPrev[ax] = v
            if (Math.abs(v) >= 0.6f && Math.abs(v - p) >= 0.5f && Math.abs(v) > bestMag) {
                bestMag = Math.abs(v)
                best = KeyMap.AXIS_BASE + ax * 2 + (if (v > 0) 1 else 0)
            }
        }
        return best
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if ((ev.source and InputDevice.SOURCE_CLASS_JOYSTICK) != 0 && ev.action == MotionEvent.ACTION_MOVE) {
            val cap = KeyBus.capture
            if (cap != null) {
                val code = capturedAxisCode(ev)
                if (code != 0) cap(code)
                return true
            }
            var code = taughtAxisCode(ev)
            if (code == 0) {
                var dx = ev.getAxisValue(MotionEvent.AXIS_HAT_X)
                var dy = ev.getAxisValue(MotionEvent.AXIS_HAT_Y)
                if (dx == 0f && dy == 0f) {
                    dx = ev.getAxisValue(MotionEvent.AXIS_X)
                    dy = ev.getAxisValue(MotionEvent.AXIS_Y)
                }
                code = when {
                    Math.abs(dy) >= Math.abs(dx) && dy < -0.6f -> KeyEvent.KEYCODE_DPAD_UP
                    Math.abs(dy) >= Math.abs(dx) && dy > 0.6f -> KeyEvent.KEYCODE_DPAD_DOWN
                    dx < -0.6f -> KeyEvent.KEYCODE_DPAD_LEFT
                    dx > 0.6f -> KeyEvent.KEYCODE_DPAD_RIGHT
                    else -> 0
                }
            }
            if (code != axisKey) {
                axisKey = code
                uiHandler.removeCallbacks(axisRepeater)
                if (code != 0) {
                    KeyBus.used.value = true
                    fireNav(code)
                    if (repeatable(code)) uiHandler.postDelayed(axisRepeater, 350)
                }
            }
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) KNav.active = false
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val cap = KeyBus.capture
        if (cap != null) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) cap(e.keyCode)
            return true
        }
        var c = e.keyCode
        // Keys the user taught the app (Settings > Navigation keys) become Up/Down/Left/Right/OK/Back/Menu everywhere.
        val na = NavMap.actionFor(c)
        var synth = false
        if (na != null) {
            when (na) {
                NavAct.BACK -> {
                    if (e.action == KeyEvent.ACTION_UP) onBackPressedDispatcher.onBackPressed()
                    return true
                }
                NavAct.MENU -> {
                    if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) KeyBus.emit(Act.MENU)
                    return true
                }
                else -> {
                    c = na.target
                    synth = true
                }
            }
        }
        if (e.action == KeyEvent.ACTION_DOWN) {
            if (c in 19..23 || c in 96..110 || c == KeyEvent.KEYCODE_ENTER) KeyBus.used.value = true
            if (c in 19..22) lastDpadAt = android.os.SystemClock.uptimeMillis()
            if (KeyBus.handleDown(c, e.repeatCount)) return true
        } else if (e.action == KeyEvent.ACTION_UP && KeyBus.handleUp(c)) {
            return true
        }
        // Everywhere else the keypad moves a highlighted item around (see KNav) and OK presses it.
        val isDir = c in 19..22
        val isOk = c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER ||
            c == KeyEvent.KEYCODE_NUMPAD_ENTER || c == KeyEvent.KEYCODE_BUTTON_A
        if (isDir || isOk) {
            if (e.action == KeyEvent.ACTION_DOWN) {
                if (isDir) KNav.move(KNav.dirOf(c)) else if (e.repeatCount == 0) KNav.confirm()
            }
            return true
        }
        if (c == KeyEvent.KEYCODE_BUTTON_B) {
            if (e.action == KeyEvent.ACTION_UP) onBackPressedDispatcher.onBackPressed()
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    private fun hasExternalKeys(): Boolean = try {
        InputDevice.getDeviceIds().any { id ->
            val d = InputDevice.getDevice(id) ?: return@any false
            if (d.isVirtual) return@any false
            val s = d.sources
            (s and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (s and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD ||
                (s and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
                ((s and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD && d.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC)
        }
    } catch (e: Exception) {
        false
    }

    override fun onStart() {
        super.onStart()
        AppFg.on.value = true
        if (Prefs.bgOnlyDl) try { ExplorerService.start(this) } catch (e: Exception) { }
        Nsd.startDiscovery()
    }

    override fun onStop() {
        super.onStop()
        AppFg.on.value = false
        Nsd.stopDiscovery()
    }

    override fun onPause() {
        foreground = false
        super.onPause()
    }

    /** A key press made from outside (remote control), handled exactly like a real key. */
    fun injectKey(code: Int) {
        runOnUiThread {
            val t = android.os.SystemClock.uptimeMillis()
            dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
            dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
        }
    }

    override fun onResume() {
        foreground = true
        super.onResume()
        if (hasExternalKeys()) KeyBus.used.value = true
        UiBus.resume.value = UiBus.resume.value + 1
    }
}

private fun applyVrWindow(ctx: Context, vrOn: Boolean, fs: Boolean) {
    val on = vrOn || fs
    val act = generateSequence(ctx) { (it as? ContextWrapper)?.baseContext }.firstOrNull { it is Activity } as? Activity ?: return
    act.requestedOrientation =
        if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    val c = WindowInsetsControllerCompat(act.window, act.window.decorView)
    if (on) {
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
        act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    } else {
        c.show(WindowInsetsCompat.Type.systemBars())
        act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}

@Composable
fun Root() {
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    val goHome = { screen = Screen.Home }
    val vr by Prefs.vr.collectAsState()
    val host = remember { OverlayHost() }
    val ctx = LocalContext.current
    LaunchedEffect(screen) {
        delay(300)
        KNav.ensureCurrent()
    }
    val fsVideo = VideoFs.on
    LaunchedEffect(Incoming.uris.size) { if (Incoming.uris.isNotEmpty()) screen = Screen.Explorer }
    LaunchedEffect(vr.on, fsVideo) { applyVrWindow(ctx, vr.on, fsVideo) }
    CompositionLocalProvider(LocalOverlayHost provides host) {
        val body: @Composable () -> Unit = {
            Box(Modifier.fillMaxSize()) {
                AdbHelpDialog()
                androidx.compose.material3.Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .focusProperties { canFocus = host.layers.isEmpty() },
                    color = androidx.compose.material3.MaterialTheme.colorScheme.background,
                    contentColor = androidx.compose.material3.MaterialTheme.colorScheme.onBackground,
                ) {
                    when (screen) {
                        is Screen.Home -> HomeScreen(go = { screen = it })
                        is Screen.Explorer -> ExplorerScreen(onBack = goHome, onSettings = { screen = Screen.Settings }, onGallery = { id, folder -> screen = Screen.Gallery(id, folder) })
                        is Screen.Settings -> SettingsScreen(onBack = goHome)
                        is Screen.MyCode -> MyCodeScreen(onBack = goHome)
                        is Screen.AddDevice -> AddDeviceScreen(onBack = goHome)
                        is Screen.Apps -> AppsScreen(peerId = (screen as Screen.Apps).peerId, onBack = goHome)
                        is Screen.Gallery -> (screen as Screen.Gallery).let { g -> GalleryScreen(sourceId = g.sourceId, initialFolder = g.folder, onBack = if (g.folder != null) ({ screen = Screen.Explorer }) else goHome) }
                        is Screen.Rc -> RemoteControlScreen(peerId = (screen as Screen.Rc).peerId, onBack = goHome)
                        is Screen.Sync -> SyncScreen(onBack = goHome)
                        is Screen.Downloads -> DownloadsScreen(peerId = (screen as Screen.Downloads).peerId, onBack = goHome)
                    }
                }
                ExternalView.path?.let { p -> ExternalViewer(p) }
                Cast.req?.let { r -> CastViewer(r) }
                OverlayLayers()
                ToastLayer()
                OverlayKeySync()
            }
        }
        if (vr.on) VrFrame(body) else body()
    }
}


@Composable
fun AdbHelpDialog() {
    val show by Perm.adbHelp.collectAsState()
    if (!show) return
    val ctx = LocalContext.current
    val cmd = "adb shell appops set ${ctx.packageName} MANAGE_EXTERNAL_STORAGE allow"
    AlertDialog(
        onDismissRequest = { Perm.adbHelp.value = false },
        title = { Text("Allow file access with ADB") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Many TVs and Android boxes have no screen for \"All files access\". Allow it from a PC or another phone:\n\n" +
                        "1. On this device: Settings > About > tap Build number 7 times, then in Developer options turn on USB debugging (or Network/Wireless debugging).\n" +
                        "2. Connect with adb, then run:\n\n$cmd\n\n" +
                        "3. Close Shadow Explorer and open it again.\n\n" +
                        "Also turn OFF \"Remove permissions and free up space\" for this app (Settings > Apps > Shadow Explorer), or Android may take the permission back.",
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("adb", cmd))
                toast("Command copied")
            }) { Text("Copy command") }
        },
        dismissButton = { TextButton(onClick = { Perm.adbHelp.value = false }) { Text("Close") } },
    )
}
