package com.example

import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest

object NetworkUtils {
    private val SKIP_IFACE = Regex("^(lo|rmnet|ccmni|dummy|tun|ppp|clat|v4-|sit|p2p|docker|veth)")

    // Lấy danh sách IPv4 của Wi-Fi / hotspot / USB, bỏ qua 4G và loopback
    fun localIps(port: Int): List<NetLink> {
        val result = ArrayList<NetLink>()
        val seen = HashSet<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return result
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                val name = nif.name ?: continue
                if (!nif.isUp || nif.isLoopback) continue
                if (SKIP_IFACE.containsMatchIn(name)) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("127.") || ip.startsWith("169.254.") || ip.startsWith("0.")) continue
                        if (seen.add(ip)) {
                            result.add(NetLink(name, ip, "http://$ip:$port/"))
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Bỏ qua lỗi đọc giao diện mạng tạm thời
        }
        // Ưu tiên Wi-Fi và hotspot lên đầu
        result.sortWith(compareBy<NetLink> { priority(it.iface) }.thenBy { it.iface })
        return result
    }

    private fun priority(iface: String): Int = when {
        iface.startsWith("wlan") -> 0
        iface.startsWith("ap") || iface.startsWith("swlan") || iface.startsWith("softap") -> 1
        iface.startsWith("rndis") || iface.startsWith("usb") -> 2
        iface.startsWith("eth") -> 3
        else -> 4
    }

    // So sánh PIN hằng thời gian (tránh rò rỉ thời gian)
    fun constantTimeEquals(a: String, b: String): Boolean {
        val ba = a.toByteArray(Charsets.UTF_8)
        val bb = b.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(ba, bb)
    }

    // Escape chuỗi JSON đơn giản, không cần thư viện ngoài
    fun jsonEscape(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format("\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        return sb.toString()
    }
}
