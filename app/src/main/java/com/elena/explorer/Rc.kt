package com.elena.explorer

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** The controlled side: this device lets a paired device see its screen (and, with the accessibility service on, touch it). */
object Rc {
    /** True while the screen is being shared (the owner tapped Allow and Android's own "Start now" dialog). */
    val active = MutableStateFlow(false)

    /** The screen capture is running (it may be waiting in standby for the next viewer when auto-accept is on). */
    val live = MutableStateFlow(false)

    /** Name of the paired device that is asking to see this screen, until the owner answers. */
    val pending = MutableStateFlow<String?>(null)

    /** Touch control: the accessibility service is switched on. */
    val inputOn = MutableStateFlow(false)

    /** A controlling device in touch mode switches the mouse pointer picture off. */
    @Volatile
    var cursorOn = true

    @Volatile
    var frame: Bitmap? = null

    @Volatile
    var seq = 0L

    @Volatile
    var screenW = 0

    @Volatile
    var screenH = 0

    private var cSeq = -1L
    private var cW = 0
    private var cQ = 0
    private var cJpeg: ByteArray? = null

    @Synchronized
    fun jpeg(w: Int, q: Int): ByteArray? {
        val b = frame ?: return null
        if (cSeq == seq && cW == w && cQ == q) return cJpeg
        val sc = if (b.width > w) Bitmap.createScaledBitmap(b, w, maxOf(1, b.height * w / b.width), true) else b
        val o = ByteArrayOutputStream()
        sc.compress(Bitmap.CompressFormat.JPEG, q, o)
        if (sc !== b) sc.recycle()
        cJpeg = o.toByteArray()
        cSeq = seq
        cW = w
        cQ = q
        return cJpeg
    }

    fun infoJson(): JSONObject = JSONObject().put("active", active.value).put("input", inputOn.value)
        .put("w", screenW).put("h", screenH).put("platform", "android")

    /** A paired device asked: show a prompt and a notification so the owner can allow it. */
    fun request(from: String) {
        if (active.value) return
        if (Prefs.rcAuto && live.value) {
            // already allowed once: let this paired device straight in
            pending.value = null
            frame = null
            active.value = true
            return
        }
        pending.value = from
        try {
            val ctx = App.instance
            if (Prefs.rcAuto && android.provider.Settings.canDrawOverlays(ctx)) {
                // allowed to open over other apps: ask Android for the screen straight away (no tap needed once PROJECT_MEDIA is allowed)
                ctx.startActivity(Intent(ctx, MainActivity::class.java).putExtra("rc_ask", true).putExtra("rc_auto", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("rc", "Remote control requests", NotificationManager.IMPORTANCE_HIGH))
            val pi = PendingIntent.getActivity(
                ctx, 7, Intent(ctx, MainActivity::class.java).putExtra("rc_ask", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = Notification.Builder(ctx, "rc").setSmallIcon(R.drawable.ic_stat).setContentTitle("$from wants to see this screen")
                .setContentText("Tap to allow remote control").setContentIntent(pi).setAutoCancel(true).build()
            nm.notify(7, n)
        } catch (e: Exception) {
        }
    }

    /** The viewer left. With auto-accept the capture stays in standby, so the next paired device gets in without a prompt. */
    fun viewerStop() {
        RcAccessibility.inst?.hideCursor()
        if (Prefs.rcAuto && live.value) active.value = false else stop()
    }

    fun stop() {
        RcAccessibility.inst?.hideCursor()
        try {
            App.instance.startService(Intent(App.instance, RcService::class.java).setAction("stop"))
        } catch (e: Exception) {
        }
        active.value = false
        live.value = false
    }

    /** Switches the touch-control service on by itself when the app was given WRITE_SECURE_SETTINGS (one adb command, see the help dialog). */
    fun enableInputByItself(ctx: android.content.Context): Boolean {
        return try {
            val cn = android.content.ComponentName(ctx, RcAccessibility::class.java).flattenToString()
            val cr = ctx.contentResolver
            val cur = android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
            if (!cur.split(':').contains(cn)) {
                android.provider.Settings.Secure.putString(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, if (cur.isEmpty()) cn else "$cur:$cn")
            }
            android.provider.Settings.Secure.putInt(cr, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun requireInput(): RcAccessibility = RcAccessibility.inst
        ?: throw SourceException("Touch control is OFF on that device. Open Shadow Explorer there and switch on Touch control (Accessibility).", 409)
}

class RcService : Service() {
    private var mp: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var last = 0L

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            shutdown()
            return START_NOT_STICKY
        }
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("rcs", "Screen sharing", NotificationManager.IMPORTANCE_LOW))
            val stopPi = PendingIntent.getService(
                this, 8, Intent(this, RcService::class.java).setAction("stop"),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = Notification.Builder(this, "rcs").setSmallIcon(R.drawable.ic_stat).setContentTitle("Screen is shared with your paired device")
                .setContentText("Tap to stop").setContentIntent(stopPi).setOngoing(true).build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(9, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(9, n)
            val mgr = getSystemService(MediaProjectionManager::class.java)
            val proj = mgr.getMediaProjection(code, data)
            mp = proj
            val ht = HandlerThread("rc-capture").also { it.start() }
            thread = ht
            val h = Handler(ht.looper)
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    shutdown()
                }
            }, h)
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
            Rc.screenW = dm.widthPixels
            Rc.screenH = dm.heightPixels
            val sc = minOf(1f, 1280f / maxOf(dm.widthPixels, dm.heightPixels))
            val cw = (dm.widthPixels * sc).toInt() and 1.inv()
            val ch = (dm.heightPixels * sc).toInt() and 1.inv()
            val r = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 2)
            reader = r
            r.setOnImageAvailableListener({ rd ->
                val img = try { rd.acquireLatestImage() } catch (e: Exception) { null } ?: return@setOnImageAvailableListener
                try {
                    if (!Rc.active.value) return@setOnImageAvailableListener
                    val now = System.currentTimeMillis()
                    if (now - last < 90) return@setOnImageAvailableListener
                    last = now
                    val pl = img.planes[0]
                    val pxStride = pl.pixelStride
                    val full = Bitmap.createBitmap(pl.rowStride / pxStride, ch, Bitmap.Config.ARGB_8888)
                    full.copyPixelsFromBuffer(pl.buffer)
                    val bmp = if (full.width != cw) Bitmap.createBitmap(full, 0, 0, cw, ch).also { full.recycle() } else full
                    Rc.frame = bmp
                    Rc.seq++
                } catch (e: Exception) {
                } finally {
                    img.close()
                }
            }, h)
            vd = proj.createVirtualDisplay("shadow-rc", cw, ch, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, h)
            Rc.live.value = true
            Rc.active.value = true
            Rc.pending.value = null
        } catch (e: Exception) {
            AppLog.add("rc", "Screen sharing could not start", e)
            toast("Screen sharing could not start: ${e.message}")
            shutdown()
        }
        return START_NOT_STICKY
    }

    private fun shutdown() {
        Rc.active.value = false
        Rc.live.value = false
        try { vd?.release() } catch (e: Exception) { }
        try { reader?.close() } catch (e: Exception) { }
        try { mp?.stop() } catch (e: Exception) { }
        try { thread?.quitSafely() } catch (e: Exception) { }
        vd = null
        reader = null
        mp = null
        Rc.frame = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (e: Exception) { }
        stopSelf()
    }

    override fun onDestroy() {
        Rc.active.value = false
        super.onDestroy()
    }
}

/** Taps, swipes, keys and text for the controlled device (the owner switches it on in Accessibility settings). */
class RcAccessibility : AccessibilityService() {
    companion object {
        @Volatile
        var inst: RcAccessibility? = null
    }

    override fun onServiceConnected() {
        inst = this
        Rc.inputOn.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        hideCursor()
        inst = null
        Rc.inputOn.value = false
        return super.onUnbind(intent)
    }

    private fun px(nx: Float, ny: Float): Pair<Float, Float> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        return Pair(nx.coerceIn(0f, 1f) * (dm.widthPixels - 1), ny.coerceIn(0f, 1f) * (dm.heightPixels - 1))
    }

    private fun go(p: Path, ms: Long) {
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, ms.coerceIn(1, 4000))).build()
        val ok = dispatchGesture(
            g,
            object : GestureResultCallback() {
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    AppLog.add("rc", "Touch gesture was cancelled by Android")
                }
            },
            null,
        )
        if (!ok) {
            AppLog.add("rc", "Android refused the touch gesture")
            throw SourceException("Android refused the touch on that device (gestures are not allowed there).", 500)
        }
    }

    // ---- acting on the items of the screen directly: works even where the box ignores injected touches
    private fun nodeAt(n: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        val r = android.graphics.Rect()
        n.getBoundsInScreen(r)
        if (!r.contains(x, y)) return null
        for (i in n.childCount - 1 downTo 0) {
            val c = n.getChild(i) ?: continue
            if (!c.isVisibleToUser) continue
            val f = nodeAt(c, x, y)
            if (f != null) return f
        }
        return n
    }

    private fun nodeAction(nx: Float, ny: Float, long: Boolean): Boolean {
        return try {
            val root = rootInActiveWindow ?: return false
            val (x, y) = px(nx, ny)
            var n = nodeAt(root, x.toInt(), y.toInt())
            while (n != null) {
                if (if (long) n.isLongClickable else n.isClickable) {
                    if (n.performAction(if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK)) return true
                }
                n = n.parent
            }
            false
        } catch (e: Exception) {
            false
        }
    }

    /** dx/dy are directions: -1 = scroll up/left (show what is above/left), +1 = down/right. */
    private fun nodeScroll(nx: Float, ny: Float, dx: Int, dy: Int): Boolean {
        return try {
            val root = rootInActiveWindow ?: return false
            val (x, y) = px(nx, ny)
            var n = nodeAt(root, x.toInt(), y.toInt())
            val acts = AccessibilityNodeInfo.AccessibilityAction::class.java
            val want = if (dy != 0) (if (dy < 0) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP else AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
            else (if (dx < 0) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT else AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT)
            val generic = if (dy < 0 || (dy == 0 && dx < 0)) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            while (n != null) {
                if (n.isScrollable) {
                    if (n.performAction(want.id)) return true
                    if (n.performAction(generic)) return true
                }
                n = n.parent
            }
            acts.hashCode() // keep the reference used
            false
        } catch (e: Exception) {
            false
        }
    }

    fun tap(nx: Float, ny: Float, ms: Long) {
        val long = ms >= 450
        if (nodeAction(nx, ny, long)) {
            AppLog.add("rc", if (long) "long press done on the item" else "tap done on the item")
            return
        }
        val (x, y) = px(nx, ny)
        AppLog.add("rc", "no item to press there, sending a touch gesture")
        go(Path().apply { moveTo(x, y); lineTo(x + 1f, y + 1f) }, if (ms < 50) 50 else ms)
    }

    /** One wheel notch of the mouse (dx, dy are notches; negative = up / left). */
    fun scroll(dx: Int, dy: Int) {
        val steps = if (dy != 0) kotlin.math.abs(dy) else kotlin.math.abs(dx)
        val sy = if (dy < 0) -1 else if (dy > 0) 1 else 0
        val sx = if (dx < 0) -1 else if (dx > 0) 1 else 0
        for (i in 0 until steps.coerceAtMost(5)) {
            if (!nodeScroll(curX, curY, sx, sy)) {
                // content moves the opposite way to the finger
                swipe(curX, curY, (curX - sx * 0.25f).coerceIn(0f, 1f), (curY - sy * 0.25f).coerceIn(0f, 1f), 200)
            }
        }
    }

    // ---- mouse pointer (a small arrow drawn above everything; Android has no real pointer we can move)
    private var curX = 0.5f
    private var curY = 0.5f
    private var cursorView: android.view.View? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    private fun dims(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    private fun showCursor() {
        if (!Rc.cursorOn) return
        main.post {
            try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val (w, h) = dims()
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                )
                lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
                lp.x = (curX * (w - 1)).toInt()
                lp.y = (curY * (h - 1)).toInt()
                val v = cursorView
                if (v == null) {
                    val nv = object : android.view.View(this) {
                        override fun onMeasure(a: Int, b: Int) = setMeasuredDimension(36, 54)
                        override fun onDraw(c: android.graphics.Canvas) {
                            val path = android.graphics.Path().apply {
                                moveTo(0f, 0f); lineTo(0f, 46f); lineTo(11f, 36f); lineTo(19f, 54f); lineTo(26f, 50f); lineTo(18f, 33f); lineTo(33f, 33f); close()
                            }
                            c.drawPath(path, android.graphics.Paint().apply { color = android.graphics.Color.WHITE; style = android.graphics.Paint.Style.FILL })
                            c.drawPath(path, android.graphics.Paint().apply { color = android.graphics.Color.BLACK; style = android.graphics.Paint.Style.STROKE; strokeWidth = 3f })
                        }
                    }
                    cursorView = nv
                    wm.addView(nv, lp)
                } else {
                    wm.updateViewLayout(v, lp)
                }
            } catch (e: Exception) {
                AppLog.add("rc", "Cannot draw the mouse pointer", e)
            }
        }
    }

    fun hideCursor() {
        main.post {
            try {
                cursorView?.let { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(it) }
            } catch (e: Exception) {
            }
            cursorView = null
        }
    }

    // ---- a finger driven by absolute pointer events from a PC (press, move, lift): the controlling device is the finger
    private var fDown = false
    private var fUp = false
    private var fStarted = false
    private var fMoved = false
    private var fBusy = false
    private var fStroke: GestureDescription.StrokeDescription? = null
    private var fStartX = 0f
    private var fStartY = 0f
    private var fPendX = 0f
    private var fPendY = 0f
    private var fLastX = 0f
    private var fLastY = 0f
    private var fDownAt = 0L
    private val fStartRun = Runnable { fingerStart() }

    /** a = move, down, up; b = l (the finger), r (press and hold), m (nothing). */
    fun mouse(nx: Float, ny: Float, a: String, b: String) {
        if (a != "move" && a != "down" && a != "up") throw SourceException("Unknown action", 400)
        main.post { try { mouseOnMain(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f), a, b) } catch (e: Exception) { AppLog.add("rc", "Mouse event failed", e) } }
    }

    private fun mouseOnMain(nx: Float, ny: Float, a: String, b: String) {
        curX = nx
        curY = ny
        if (a == "move") {
            showCursor()
            if (fDown) {
                fPendX = nx
                fPendY = ny
                val (ax, ay) = px(fStartX, fStartY)
                val (bx, by) = px(nx, ny)
                if (!fMoved && kotlin.math.abs(bx - ax) + kotlin.math.abs(by - ay) > 16f) fMoved = true
                if (fMoved && !fStarted) fingerStart()
            }
            return
        }
        if (b == "m") return
        if (b == "r") {
            if (a == "down") { showCursor(); tap(nx, ny, 700) }
            return
        }
        if (a == "down") {
            fingerReset()
            fDown = true
            fStartX = nx; fStartY = ny; fPendX = nx; fPendY = ny; fLastX = nx; fLastY = ny
            fDownAt = System.currentTimeMillis()
            showCursor()
            main.postDelayed(fStartRun, 150)
        } else if (fDown) {
            fPendX = nx
            fPendY = ny
            fUp = true
            if (!fStarted) {
                // lifted before the finger was down for real: a plain tap (or a long press)
                main.removeCallbacks(fStartRun)
                val held = System.currentTimeMillis() - fDownAt
                val (sx, sy) = Pair(fStartX, fStartY)
                val moved = fMoved
                fingerReset()
                if (moved) {
                    fDown = true; fUp = true; fStartX = sx; fStartY = sy; fPendX = nx; fPendY = ny; fLastX = sx; fLastY = sy
                    fingerStart()
                } else tap(sx, sy, if (held >= 450) held else 50)
            } else if (!fBusy) fingerSend()
        }
    }

    private fun fingerReset() {
        main.removeCallbacks(fStartRun)
        fDown = false; fUp = false; fStarted = false; fMoved = false; fBusy = false; fStroke = null
    }

    private fun fingerStart() {
        if (!fDown || fStarted) return
        fStarted = true
        fingerSend()
    }

    /** One piece of the finger's path. The next piece follows as soon as this one is done, until the finger is lifted. */
    private fun fingerSend() {
        if (fBusy || !fDown) return
        val (ax, ay) = px(fLastX, fLastY)
        var (bx, by) = px(fPendX, fPendY)
        if (kotlin.math.abs(bx - ax) < 1f && kotlin.math.abs(by - ay) < 1f) bx = ax + 1f
        val ex = fPendX
        val ey = fPendY
        val last = fUp
        val path = Path().apply { moveTo(ax, ay); lineTo(bx, by) }
        val prev = fStroke
        val sd = if (prev == null) GestureDescription.StrokeDescription(path, 0, if (last) 40L else 100L, !last)
        else prev.continueStroke(path, 0, if (last) 40L else 100L, !last)
        fStroke = sd
        fBusy = true
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(sd).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    fBusy = false
                    fLastX = ex
                    fLastY = ey
                    if (last) fingerReset() else if (fDown) fingerSend()
                }

                override fun onCancelled(g: GestureDescription?) {
                    AppLog.add("rc", "Finger gesture was cancelled by Android")
                    fingerReset()
                }
            },
            main,
        )
        if (!ok) {
            AppLog.add("rc", "Android refused the finger gesture")
            fingerReset()
        }
    }

    private var wheelV = 0.0
    private var wheelH = 0.0

    /** Smooth scrolling in wheel units (120 = one notch): v > 0 = up, h > 0 = right. Done a notch at a time. */
    fun wheel(v: Int, h: Int) {
        wheelV += v
        wheelH += h
        val nv = (wheelV / 120).toInt()
        val nh = (wheelH / 120).toInt()
        if (nv != 0) { wheelV -= nv * 120; scroll(0, -nv) }
        if (nh != 0) { wheelH -= nh * 120; scroll(nh, 0) }
    }

    fun move(dx: Float, dy: Float) {
        curX = (curX + dx).coerceIn(0f, 1f)
        curY = (curY + dy).coerceIn(0f, 1f)
        showCursor()
    }

    /** Left click = a tap where the pointer is. Right click = press and hold there (opens the item's menu). */
    fun click(b: String) {
        when (b) {
            "l" -> {
                showCursor()
                tap(curX, curY, 50)
            }
            "r" -> {
                showCursor()
                tap(curX, curY, 700) // press and hold = the item's menu
            }
            else -> throw SourceException("Unknown button", 400)
        }
    }

    /** TV-remote style: moves the focus with the arrows and presses the focused item with OK. */
    fun dpad(k: String) {
        // Shadow Explorer itself is driven by its own keypad handling, so give it real key presses
        if (MainActivity.foreground) {
            val code = when (k) { "up" -> 19; "down" -> 20; "left" -> 21; "right" -> 22; "ok" -> 23; else -> throw SourceException("Unknown key", 400) }
            MainActivity.inst?.injectKey(code)
            return
        }
        if (Build.VERSION.SDK_INT >= 33) {
            val a = when (k) { "up" -> 16; "down" -> 17; "left" -> 18; "right" -> 19; "ok" -> 20; else -> throw SourceException("Unknown key", 400) }
            if (performGlobalAction(a)) return
        }
        val root = rootInActiveWindow ?: throw SourceException("Nothing on that screen can be navigated.", 409)
        val cur = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        if (k == "ok") {
            var n: AccessibilityNodeInfo? = cur ?: throw SourceException("Nothing is focused on that screen. Use the arrows first.", 409)
            while (n != null) {
                if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                n = n.parent
            }
            throw SourceException("The focused item cannot be pressed.", 409)
        }
        val dir = when (k) {
            "up" -> android.view.View.FOCUS_UP
            "down" -> android.view.View.FOCUS_DOWN
            "left" -> android.view.View.FOCUS_LEFT
            "right" -> android.view.View.FOCUS_RIGHT
            else -> throw SourceException("Unknown key", 400)
        }
        if (cur == null) {
            fun first(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                if (n.isFocusable && n.isVisibleToUser) return n
                for (i in 0 until n.childCount) {
                    val r = n.getChild(i)?.let { first(it) }
                    if (r != null) return r
                }
                return null
            }
            first(root)?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            return
        }
        val next = cur.focusSearch(dir)
        if (next != null) next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) {
        if (ms < 700) {
            // a quick swipe on a list: scroll the list itself when it offers that
            val ddx = x2 - x1
            val ddy = y2 - y1
            val vertical = kotlin.math.abs(ddy) >= kotlin.math.abs(ddx)
            if (kotlin.math.abs(ddx) + kotlin.math.abs(ddy) > 0.05f &&
                nodeScroll(x1, y1, if (vertical) 0 else (if (ddx > 0) -1 else 1), if (vertical) (if (ddy > 0) -1 else 1) else 0)
            ) return
        }
        val (ax, ay) = px(x1, y1)
        val (bx, by) = px(x2, y2)
        go(Path().apply { moveTo(ax, ay); lineTo(bx, by) }, maxOf(ms, 80))
    }

    fun key(k: String) {
        when (k) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "forward" -> throw SourceException("Android has no Forward button.", 409)
            "backspace" -> edit { it.dropLast(1) }
            else -> throw SourceException("Unknown key", 400)
        }
    }

    fun text(t: String) = edit { it + t }

    private fun edit(f: (String) -> String) {
        val node: AccessibilityNodeInfo = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: throw SourceException("No text box is selected on that device. Tap a text box first.", 409)
        val cur = if (node.isShowingHintText) "" else node.text?.toString() ?: ""
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, f(cur)) }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
