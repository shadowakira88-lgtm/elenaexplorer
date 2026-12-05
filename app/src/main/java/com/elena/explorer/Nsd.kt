package com.elena.explorer

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Local-network discovery (mDNS). Lets a phone find its partner again when the Wi-Fi router
 * hands out a new IP address, without having to pair again.
 */
object Nsd {
    private const val TYPE = "_elenaexp._tcp."
    private const val PREFIX = "ElenaExplorer-"

    private var mgr: NsdManager? = null
    private var reg: NsdManager.RegistrationListener? = null
    private var disc: NsdManager.DiscoveryListener? = null
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    /** device-id prefix (first 8 chars) -> "host:port" */
    val found = MutableStateFlow<Map<String, String>>(emptyMap())

    fun init(ctx: Context) {
        mgr = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }

    @Synchronized
    fun register(port: Int) {
        val m = mgr ?: return
        unregister()
        val info = NsdServiceInfo()
        info.serviceName = PREFIX + Prefs.deviceId.take(8)
        info.serviceType = TYPE
        info.port = port
        val l = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
        }
        reg = l
        try {
            m.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            reg = null
        }
    }

    @Synchronized
    fun unregister() {
        val m = mgr ?: return
        reg?.let {
            try {
                m.unregisterService(it)
            } catch (e: Exception) {
            }
        }
        reg = null
    }

    @Synchronized
    fun startDiscovery() {
        val m = mgr ?: return
        if (disc != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                disc = null
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceName.startsWith(PREFIX)) return
                enqueue(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val key = serviceInfo.serviceName.removePrefix(PREFIX).take(8)
                found.value = found.value - key
            }
        }
        disc = l
        try {
            m.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            disc = null
        }
    }

    @Synchronized
    fun stopDiscovery() {
        val m = mgr ?: return
        disc?.let {
            try {
                m.stopServiceDiscovery(it)
            } catch (e: Exception) {
            }
        }
        disc = null
    }

    @Synchronized
    private fun enqueue(si: NsdServiceInfo) {
        queue.addLast(si)
        pump()
    }

    @Synchronized
    private fun pump() {
        if (resolving) return
        val m = mgr ?: return
        val si = queue.removeFirstOrNull() ?: return
        resolving = true
        try {
            @Suppress("DEPRECATION")
            m.resolveService(si, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    done()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    try {
                        val key = serviceInfo.serviceName.removePrefix(PREFIX).take(8)
                        val host = serviceInfo.host?.hostAddress
                        if (host != null && key != Prefs.deviceId.take(8)) {
                            found.value = found.value + (key to "$host:${serviceInfo.port}")
                        }
                    } finally {
                        done()
                    }
                }
            })
        } catch (e: Exception) {
            resolving = false
        }
    }

    @Synchronized
    private fun done() {
        resolving = false
        pump()
    }
}
