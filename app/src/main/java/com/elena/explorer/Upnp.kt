package com.elena.explorer

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory

/** Asks the home router (UPnP / IGD) to forward a TCP port to this phone. */
object Upnp {
    class Gateway(val controlUrl: String, val serviceType: String, val routerHost: String)

    class UpnpException(val code: Int, msg: String) : Exception(msg)

    fun discover(): Gateway? {
        val locations = LinkedHashSet<String>()
        try {
            DatagramSocket().use { s ->
                s.soTimeout = 1200
                val addr = InetAddress.getByName("239.255.255.250")
                val targets = listOf(
                    "urn:schemas-upnp-org:device:InternetGatewayDevice:1",
                    "urn:schemas-upnp-org:device:InternetGatewayDevice:2",
                    "urn:schemas-upnp-org:service:WANIPConnection:1",
                    "upnp:rootdevice",
                )
                for (st in targets) {
                    val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n").toByteArray()
                    s.send(DatagramPacket(msg, msg.size, addr, 1900))
                    val buf = ByteArray(2048)
                    val end = System.currentTimeMillis() + 1500
                    while (System.currentTimeMillis() < end) {
                        try {
                            val p = DatagramPacket(buf, buf.size)
                            s.receive(p)
                            val txt = String(p.data, 0, p.length)
                            Regex("(?im)^location:\\s*(\\S+)").find(txt)?.groupValues?.get(1)
                                ?.let { locations += it }
                        } catch (e: SocketTimeoutException) {
                            break
                        }
                    }
                    if (locations.isNotEmpty()) break
                }
            }
        } catch (e: Exception) {
        }
        for (loc in locations.take(6)) {
            try {
                val g = describe(loc)
                if (g != null) return g
            } catch (e: Exception) {
            }
        }
        return null
    }

    private fun httpGet(u: String): String {
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 5000
        try {
            return c.inputStream.bufferedReader().readText()
        } finally {
            c.disconnect()
        }
    }

    private fun describe(loc: String): Gateway? {
        val xml = httpGet(loc)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(InputSource(StringReader(xml)))
        val urlBase = doc.getElementsByTagName("URLBase").item(0)?.textContent?.trim()
            ?.takeIf { it.isNotEmpty() }
        val services = doc.getElementsByTagName("service")
        var best: Gateway? = null
        for (i in 0 until services.length) {
            val el = services.item(i) as? Element ?: continue
            val st = el.getElementsByTagName("serviceType").item(0)?.textContent?.trim() ?: continue
            val cu = el.getElementsByTagName("controlURL").item(0)?.textContent?.trim() ?: continue
            if (st.contains("WANIPConnection") || st.contains("WANPPPConnection")) {
                val full = URL(URL(urlBase ?: loc), cu).toString()
                val g = Gateway(full, st, URL(loc).host)
                if (st.contains("WANIPConnection")) return g
                if (best == null) best = g
            }
        }
        return best
    }

    private fun soap(gw: Gateway, action: String, args: List<Pair<String, String>>): String {
        val body = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
            "<u:$action xmlns:u=\"${gw.serviceType}\">" +
            args.joinToString("") { "<${it.first}>${it.second}</${it.first}>" } +
            "</u:$action></s:Body></s:Envelope>"
        val c = URL(gw.controlUrl).openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 6000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        c.setRequestProperty("SOAPAction", "\"${gw.serviceType}#$action\"")
        try {
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val txt = stream?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) {
                val ec = Regex("<errorCode>(\\d+)</errorCode>").find(txt)?.groupValues?.get(1)?.toIntOrNull() ?: code
                val ed = Regex("<errorDescription>(.*?)</errorDescription>").find(txt)?.groupValues?.get(1)
                    ?: "HTTP $code"
                throw UpnpException(ec, ed)
            }
            return txt
        } finally {
            c.disconnect()
        }
    }

    fun addMapping(gw: Gateway, port: Int, internalIp: String, lease: Int) {
        soap(
            gw, "AddPortMapping",
            listOf(
                "NewRemoteHost" to "",
                "NewExternalPort" to "$port",
                "NewProtocol" to "TCP",
                "NewInternalPort" to "$port",
                "NewInternalClient" to internalIp,
                "NewEnabled" to "1",
                "NewPortMappingDescription" to "ElenaExplorer",
                "NewLeaseDuration" to "$lease",
            ),
        )
    }

    fun deleteMapping(gw: Gateway, port: Int) {
        soap(
            gw, "DeletePortMapping",
            listOf("NewRemoteHost" to "", "NewExternalPort" to "$port", "NewProtocol" to "TCP"),
        )
    }

    fun externalIp(gw: Gateway): String? {
        val r = soap(gw, "GetExternalIPAddress", emptyList())
        return Regex("<NewExternalIPAddress>(.*?)</NewExternalIPAddress>").find(r)?.groupValues?.get(1)
            ?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun localIpFor(gw: Gateway): String? {
        return try {
            DatagramSocket().use { s ->
                s.connect(InetAddress.getByName(gw.routerHost), 1900)
                s.localAddress.hostAddress?.takeIf { it != "0.0.0.0" }
            }
        } catch (e: Exception) {
            null
        }
    }
}
