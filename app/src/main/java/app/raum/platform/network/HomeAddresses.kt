package app.raum.platform.network

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Adressen im Heimnetz – für die kleinen Server des Panels (MOVA-Anmeldung, KI-Assistenten). */
object HomeAddresses {

    /** Heimnetz: private IPv4, Loopback (adb forward), Link-local, IPv6 ULA. */
    fun isHomeAddress(a: InetAddress): Boolean = a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress ||
        (a is Inet6Address && (a.address[0].toInt() and 0xFE) == 0xFC)

    /** IPv4 des Panels im Heimnetz (WLAN/LAN), sonst ULA-IPv6. */
    fun lanAddress(): InetAddress? {
        val all = runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrDefault(emptyList())
            .filter { runCatching { it.isUp && !it.isLoopback && !it.isVirtual }.getOrDefault(false) }
            .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
        return all.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?: all.firstOrNull { it is Inet6Address && (it.address[0].toInt() and 0xFE) == 0xFC }
    }

    /** Für URLs: IPv6 in eckigen Klammern, ohne Zonen-ID. */
    fun urlHost(a: InetAddress): String =
        if (a is Inet6Address) "[${a.hostAddress?.substringBefore('%')}]" else a.hostAddress.orEmpty()
}
