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
        if (Prefs.rcAuto && live.value) active.value = false else stop()
    }

    fun stop() {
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
        dispatchGesture(g, null, null)
    }

    fun tap(nx: Float, ny: Float, ms: Long) {
        val (x, y) = px(nx, ny)
        go(Path().apply { moveTo(x, y) }, if (ms < 50) 50 else ms)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) {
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
