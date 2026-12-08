package com.airlink.protocol

import java.net.Inet4Address
import java.net.NetworkInterface

/** Which local IPv4 addresses sit on the Wi-Fi (hotspot client) side and the USB tether side. */
data class NetPlan(val wifiIp: String?, val usbIp: String?, val details: String = "") {
    val ready get() = wifiIp != null && usbIp != null
}

object NetDiscovery {
    private val wifiPrefixes = listOf("wlan", "swlan", "wifi", "ap")
    private val usbPrefixes = listOf("rndis", "usb", "ncm", "eth")
    fun classify(name: String): String? {
        val n = name.lowercase()
        return when {
            usbPrefixes.any { n.startsWith(it) } -> "usb"
            wifiPrefixes.any { n.startsWith(it) } -> "wifi"
            else -> null
        }
    }

    /** Pure function for testing: input is (interfaceName, ipv4 addresses) pairs for interfaces that are up. */
    fun plan(ifaces: List<Pair<String, List<String>>>): NetPlan {
        var wifi: String? = null; var usb: String? = null; val sb = StringBuilder()
        for ((name, addrs) in ifaces) {
            val a = addrs.firstOrNull { !it.startsWith("169.254.") } ?: continue
            sb.append("$name=$a ")
            when (classify(name)) { "wifi" -> if (wifi == null) wifi = a; "usb" -> if (usb == null) usb = a }
        }
        return NetPlan(wifi, usb, sb.toString().trim())
    }

    fun discoverSystem(): NetPlan {
        val list = ArrayList<Pair<String, List<String>>>()
        for (ni in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
            if (!ni.isUp || ni.isLoopback) continue
            val v4 = ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { it.hostAddress!! }
            if (v4.isNotEmpty()) list.add(ni.name to v4)
        }
        return plan(list)
    }

    /** Pick the local address of this device that lies in the same /24 as [peer] (used by the sender to bind to the hotspot interface). */
    fun localAddressNear(peer: String): String? {
        val pp = peer.split('.'); if (pp.size != 4) return null
        for (ni in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
            if (!ni.isUp) continue
            for (a in ni.inetAddresses.toList().filterIsInstance<Inet4Address>()) {
                val s = a.hostAddress!!.split('.')
                if (s.size == 4 && s[0] == pp[0] && s[1] == pp[1] && s[2] == pp[2]) return a.hostAddress
            }
        }
        return null
    }
}
