package com.elena.explorer

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import java.io.File

/**
 * "Always keep Shadow Explorer running": a second small process (":wd") looks every 5 seconds whether the app's
 * main process is alive, and starts it again if not. The main process does the same for the watchdog, so each one
 * brings the other back. The on/off switch is a marker file because two processes cannot share settings reliably.
 */
object KeepAlive {
    private fun marker(ctx: Context) = File(ctx.filesDir, "keepalive")

    fun enabled(ctx: Context): Boolean = marker(ctx).exists()

    /** Makes the marker follow the setting and (un)starts the watchdog. Called when the app starts and when the switch changes. */
    fun sync(ctx: Context) {
        try {
            if (Prefs.keepAlive && !Prefs.bgOnlyDl) {
                marker(ctx).apply { if (!exists()) createNewFile() }
                ensureWatchdog(ctx)
            } else {
                marker(ctx).delete()
            }
        } catch (e: Exception) {
        }
    }

    fun alive(ctx: Context, processName: String): Boolean {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.runningAppProcesses?.any { it.processName == processName } == true
    }

    fun ensureWatchdog(ctx: Context) {
        if (!alive(ctx, ctx.packageName + ":wd")) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, WatchdogService::class.java))
            } catch (e: Exception) {
                AppLog.add("keepalive", "Could not start the watchdog", e)
            }
        }
    }

    fun isMainProcess(ctx: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName()
        else try { File("/proc/self/cmdline").readText().trim('\u0000') } catch (e: Exception) { ctx.packageName }
        return name == ctx.packageName
    }

    /** Main process: look at the watchdog every 5 seconds. */
    fun startMainLoop(ctx: Context) {
        Thread {
            while (true) {
                try {
                    Thread.sleep(5000)
                    if (enabled(ctx)) ensureWatchdog(ctx)
                } catch (e: Exception) {
                }
            }
        }.also { it.isDaemon = true }.start()
    }
}

/** Runs in its own process (see the manifest). Must not touch Prefs, AppLog or anything of the main process. */
class WatchdogService : Service() {
    @Volatile
    private var running = false
    private var lastKick = 0L

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("wd", "Keep running", NotificationManager.IMPORTANCE_MIN))
            val n = Notification.Builder(this, "wd").setSmallIcon(R.drawable.ic_stat).setContentTitle("Shadow Explorer is kept running").setOngoing(true).build()
            if (Build.VERSION.SDK_INT >= 34) startForeground(43, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(43, n)
        } catch (e: Exception) {
        }
        if (!running) {
            running = true
            Thread {
                while (running) {
                    try {
                        if (!KeepAlive.enabled(this)) {
                            running = false
                            stopSelf()
                            break
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastKick > 12000 && !KeepAlive.alive(this, packageName)) {
                            lastKick = now
                            try { ExplorerService.start(this) } catch (e: Exception) { }
                            // bring the app itself to the front too (Android allows this once "display over other apps" is on, see the adb line)
                            if (android.provider.Settings.canDrawOverlays(this)) {
                                try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
                            }
                        }
                        Thread.sleep(5000)
                    } catch (e: InterruptedException) {
                        break
                    } catch (e: Exception) {
                    }
                }
            }.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }
}
