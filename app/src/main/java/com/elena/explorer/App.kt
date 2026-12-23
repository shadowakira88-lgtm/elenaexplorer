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
