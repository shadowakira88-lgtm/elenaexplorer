package com.elena.explorer

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class App : Application() {
    companion object {
        lateinit var instance: App
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        if (!KeepAlive.isMainProcess(this)) return // the watchdog process needs none of the app
        Prefs.init(this)
        Nsd.init(this)
        KeyMap.load()
        RemoteYt.init(this)
        RemoteDl.init(this)
        // record why the app closed by itself, so the log (Settings → share log) shows it
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { AppLog.add("crash", "App stopped on thread ${t.name}", e) } catch (_: Throwable) { }
            prev?.uncaughtException(t, e)
        }
        AppLog.add("app", "App started")
        KeepAlive.sync(this)
        KeepAlive.startMainLoop(this)
        Sync.start()
        // why did the previous run end? (Android keeps the reason: native crash, out of memory, killed, ...)
        Thread {
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                    val prev1 = am.getHistoricalProcessExitReasons(packageName, 0, 3).firstOrNull()
                    if (prev1 != null) {
                        val rs = when (prev1.reason) {
                            android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH (java)"
                            android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY (killed, out of memory)"
                            android.app.ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                            android.app.ApplicationExitInfo.REASON_ANR -> "ANR (not responding)"
                            android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                            android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                            android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
                            android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                            android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
                            else -> "reason ${prev1.reason}"
                        }
                        AppLog.add("app", "Previous run ended: $rs, ${prev1.description ?: ""}, memory ${prev1.pss / 1024} MB")
                    }
                }
            } catch (e: Throwable) {
            }
        }.start()
        Thread { try { Tls.init(this) } catch (e: Exception) { } }.start()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action == Intent.ACTION_BOOT_COMPLETED &&
            ((Prefs.sharing.value && Prefs.autoStart) || (Prefs.dlKeepAlive && RemoteDl.activeCount() > 0))
        ) {
            try {
                ExplorerService.start(c)
            } catch (e: Exception) {
            }
        }
    }
}
