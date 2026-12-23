package com.moonlight.tizen.installer

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL

data class DiscoveredTv(
    val ip: String,
    val name: String,
    val model: String,
    val developerMode: Boolean,
    val developerIp: String
)

object TvDiscovery {
    private const val SSDP_HOST = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val SAMSUNG_REST_PORT = 8001
    private val SEARCH_TARGETS = listOf(
        "urn:samsung.com:device:RemoteControlReceiver:1",
        "ssdp:all"
    )

    suspend fun discoverSamsungTvs(context: Context, timeoutMs: Long = 3500L): List<DiscoveredTv> =
        withContext(Dispatchers.IO) {
            val ips = ssdpSearchIps(context.applicationContext, timeoutMs)
            coroutineScope {
                ips.map { ip -> async { querySamsungTv(ip) } }.awaitAll()
            }.filterNotNull().sortedBy { it.ip }
        }

    suspend fun querySamsungTv(ip: String): DiscoveredTv? {
        return try {
            val resp = HttpClient.get("http://$ip:$SAMSUNG_REST_PORT/api/v2/", timeoutMs = 2000)
            if (!resp.isOk) return null
            val root = JSONObject(resp.body)
            val device = root.optJSONObject("device") ?: return null
            val type = root.optString("type").lowercase()
            val name = device.optString("name").ifBlank { "Samsung TV" }
            val model = device.optString("modelName").ifBlank { "Tizen TV" }
            if (!type.contains("samsung") && !name.contains("samsung", ignoreCase = true) && !device.has("developerMode")) {
                return null
            }
            val devMode = device.optString("developerMode") == "1"
            val devIp = device.optString("developerIP").trim()
            DiscoveredTv(
                ip = ip,
                name = name,
                model = model,
                developerMode = devMode,
                developerIp = devIp
            )
        } catch (_: Exception) {
            null
        }
    }

    fun localIpv4Addresses(): List<String> {
        val result = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { result.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun ssdpSearchIps(context: Context, timeoutMs: Long): Set<String> {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = wifi?.createMulticastLock("moonlight-tizen-ssdp")?.apply {
            setReferenceCounted(false)
            acquire()
        }
        val ips = linkedSetOf<String>()
        try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.broadcast = true
                socket.soTimeout = 250
                socket.bind(InetSocketAddress(0))
                val group = InetAddress.getByName(SSDP_HOST)
                for (target in SEARCH_TARGETS) {
                    val msg = buildString {
                        append("M-SEARCH * HTTP/1.1\r\n")
                        append("HOST: $SSDP_HOST:$SSDP_PORT\r\n")
                        append("MAN: \"ssdp:discover\"\r\n")
                        append("MX: 1\r\n")
                        append("ST: $target\r\n")
                        append("USER-AGENT: MoonlightTizenInstaller/1.0 UPnP/1.1\r\n\r\n")
                    }.toByteArray()
                    socket.send(DatagramPacket(msg, msg.size, group, SSDP_PORT))
                }

                val deadline = System.currentTimeMillis() + timeoutMs
                val buffer = ByteArray(8192)
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val location = text.lines()
                        .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
                        ?.substringAfter(':')
                        ?.trim()
                    val ip = location?.let {
                        try { URL(it).host } catch (_: Exception) { null }
                    } ?: packet.address?.hostAddress
                    if (!ip.isNullOrBlank() && ip.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) {
                        ips.add(ip)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try { lock?.release() } catch (_: Exception) {}
        }
        return ips
    }
}
