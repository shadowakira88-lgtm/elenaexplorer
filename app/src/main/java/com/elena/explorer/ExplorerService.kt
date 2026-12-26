package com.elena.explorer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Foreground service: keeps the file server, the router port mapping and running transfers alive
 * while the app is in the background. Stops itself when there is nothing left to do.
 */
class ExplorerService : Service() {
    companion object {
        private const val CH = "explorer"
        private const val NID = 41
        private const val ACTION_STOP = "com.elena.explorer.STOP_SHARING"

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, ExplorerService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var server: FileServer? = null
    private var upnpThread: Thread? = null
    private var monitorThread: Thread? = null

    @Volatile
    private var bgRun = false
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var observing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "File sharing", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) Prefs.setSharing(false)
        try {
            val n = buildNotification(Prefs.sharing.value, Transfers.state.value, RemoteDl.jobs.value)
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NID, n)
            }
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!observing) {
            observing = true
            scope.launch {
                combine(Prefs.sharing, Transfers.state, RemoteDl.jobs, AppFg.on) { s, t, d, f -> Triple(s, t, d) }.collect { (sharing0, t, d) ->
                    fun idleNow() = Prefs.bgOnlyDl && !AppFg.on.value &&
                        Transfers.state.value.let { it == null || it.finished } && RemoteDl.activeCount() == 0 && Sync.running.value.isEmpty()
                    var sharing = sharing0
                    if (idleNow()) {
                        // battery saver: wait a little (the user may just be switching apps), then switch everything off
                        delay(20_000)
                        if (idleNow()) {
                            applySharing(false)
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                            return@collect
                        }
                    }
                    sharing = Prefs.sharing.value
                    applySharing(sharing)
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(NID, buildNotification(sharing, Transfers.state.value, RemoteDl.jobs.value))
                    val transferring = t != null && !t.finished
                    val downloading = d.any { it.active }
                    if (!sharing && !transferring && !downloading) {
                        delay(2000)
                        if (!Prefs.sharing.value && Transfers.state.value.let { it == null || it.finished } && RemoteDl.activeCount() == 0) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                }
            }
        }
        return if (Prefs.dlKeepAlive || Prefs.sharing.value) START_STICKY else START_NOT_STICKY
    }

    /** Swiped away from recents while downloads are running: ask the system to bring the service back. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (Prefs.dlKeepAlive && RemoteDl.activeCount() > 0) {
            try {
                val pi = PendingIntent.getForegroundService(
                    this, 5, Intent(this, ExplorerService::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                getSystemService(android.app.AlarmManager::class.java)
                    .set(android.app.AlarmManager.ELAPSED_REALTIME, android.os.SystemClock.elapsedRealtime() + 3000, pi)
            } catch (e: Exception) {
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun buildNotification(sharing: Boolean, t: TransferState?, dl: List<DlJob> = emptyList()): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        val transferring = t != null && !t.finished
        if (transferring && t != null) {
            b.setContentTitle(t.title)
            b.setContentText(t.currentFile)
            if (t.bytesTotal > 0) {
                b.setProgress(100, ((t.bytesDone * 100) / t.bytesTotal).toInt().coerceIn(0, 100), false)
            } else {
                b.setProgress(0, 0, true)
            }
        } else if (dl.any { it.active }) {
            val act = dl.filter { it.active }
            b.setContentTitle("Downloading for a paired phone")
            b.setContentText(if (act.size == 1) act[0].shownName else "${act.size} files")
            val tot = act.sumOf { it.total }
            if (tot > 0) b.setProgress(100, ((act.sumOf { it.done } * 100) / tot).toInt().coerceIn(0, 100), false)
            else b.setProgress(0, 0, true)
        } else {
            b.setContentTitle(if (sharing) "Sharing this phone" else "Shadow Explorer")
            b.setContentText(
                if (sharing) "Other paired phones can reach your files" else "Finishing up...",
            )
        }
        if (sharing) {
            val stop = PendingIntent.getService(
                this, 1, Intent(this, ExplorerService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            b.addAction(0, "Stop sharing", stop)
        }
        return b.build()
    }

    // ---- sharing on/off ----

    @Synchronized
    private fun applySharing(on: Boolean) {
        if (on && server == null) {
            try {
                Tls.init(this)
                val s = FileServer(Prefs.port)
                s.start()
                server = s
            } catch (e: Exception) {
                ServerState.error.value = "Cannot start server on port ${Prefs.port}: ${e.message}"
                Prefs.setSharing(false)
                return
            }
            ServerState.error.value = null
            ServerState.running.value = true
            ServerState.upnpOk.value = false
            ServerState.upnp.value = "Starting..."
            acquireLocks()
            Nsd.register(Prefs.port)
            ServerState.lanAddrs.value = Net.lanIps()
            bgRun = true
            monitorThread = Thread({ monitorLoop() }, "elx-monitor").apply { isDaemon = true; start() }
            upnpThread = Thread({ upnpLoop() }, "elx-upnp").apply { isDaemon = true; start() }
            Thread({ wanLoop() }, "elx-wan").apply { isDaemon = true; start() }
        } else if (!on && server != null) {
            bgRun = false
            monitorThread?.interrupt()
            upnpThread?.interrupt()
            monitorThread = null
            upnpThread = null
            server?.stop()
            server = null
            Nsd.unregister()
            releaseLocks()
            ServerState.running.value = false
            ServerState.upnpOk.value = false
            ServerState.upnp.value = "Sharing is off"
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "elenaexplorer:server").apply {
                setReferenceCounted(false)
                acquire()
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "elenaexplorer:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicast = wm.createMulticastLock("elenaexplorer:mc").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            wake?.takeIf { it.isHeld }?.release()
            wifi?.takeIf { it.isHeld }?.release()
            multicast?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
        }
        wake = null
        wifi = null
        multicast = null
    }

    // ---- background loops ----

    private fun monitorLoop() {
        try {
            while (bgRun) {
                ServerState.lanAddrs.value = Net.lanIps()
                Thread.sleep(15_000)
            }
        } catch (e: InterruptedException) {
        }
    }

    /** Sleeps up to [ms], but wakes early when sharing stops or the user taps "retry". */
    private fun sleepWhile(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (bgRun && System.currentTimeMillis() < end) {
            if (ServerState.retryUpnp.getAndSet(false)) return
            Thread.sleep(500)
        }
    }

    private fun refreshWebIp() {
        val w = Net.fetchWebIp()
        if (w != null) ServerState.webIp.value = w
    }

    private fun wanLoop() {
        while (bgRun) {
            if (Prefs.wanPublish) {
                val ok = Wan.publish()
                sleepWhile(if (ok) 5 * 60_000L else 60_000L)
            } else {
                Wan.status.value = "Off"
                sleepWhile(15_000L)
            }
        }
    }

    private fun upnpLoop() {
        var gw: Upnp.Gateway? = null
        var mappedPort = -1
        try {
            while (bgRun) {
                val port = Prefs.port
                if (!Prefs.upnp) {
                    ServerState.upnpOk.value = false
                    ServerState.upnp.value = "Automatic port forwarding is off - forward the port manually for internet access"
                    refreshWebIp()
                    sleepWhile(10 * 60_000L)
                    continue
                }
                ServerState.upnp.value = "Looking for your router (UPnP)..."
                if (gw == null) gw = Upnp.discover()
                val g = gw
                if (g == null) {
                    ServerState.upnpOk.value = false
                    ServerState.upnp.value =
                        "Router did not answer UPnP. Turn UPnP on in the router, or forward the port manually."
                    refreshWebIp()
                    sleepWhile(60_000L)
                    continue
                }
                try {
                    val ip = Upnp.localIpFor(g) ?: Net.lanIps().firstOrNull()
                        ?: throw IllegalStateException("No Wi-Fi address")
                    try {
                        Upnp.addMapping(g, port, ip, 0)
                    } catch (e: Upnp.UpnpException) {
                        when (e.code) {
                            725 -> Upnp.addMapping(g, port, ip, 3600)
                            718 -> {
                                try {
                                    Upnp.deleteMapping(g, port)
                                } catch (x: Exception) {
                                }
                                Upnp.addMapping(g, port, ip, 0)
                            }
                            else -> throw e
                        }
                    }
                    mappedPort = port
                    val ext = try {
                        Upnp.externalIp(g)
                    } catch (e: Exception) {
                        null
                    }
                    ServerState.routerExtIp.value = ext
                    refreshWebIp()
                    val web = ServerState.webIp.value
                    ServerState.cgnat.value = ext != null &&
                        (Net.isPrivateIp(ext) || Net.isCgnatIp(ext) || (web != null && web != ext))
                    ServerState.upnpOk.value = true
                    ServerState.upnp.value = "Port $port forwarded on the router (UPnP)"
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    ServerState.upnpOk.value = false
                    ServerState.upnp.value = "Port forwarding failed: ${e.message}"
                    gw = null
                }
                sleepWhile(20 * 60_000L)
            }
        } catch (e: InterruptedException) {
        } finally {
            val g = gw
            if (g != null && mappedPort > 0) {
                try {
                    Upnp.deleteMapping(g, mappedPort)
                } catch (e: Exception) {
                }
            }
        }
    }

    override fun onDestroy() {
        applySharing(false)
        scope.cancel()
        super.onDestroy()
    }
}
