package io.github.mangi.nexo.core

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

fun isPublicNetworkAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
        address.isSiteLocalAddress || address.isMulticastAddress) return false
    val bytes = address.address.map { it.toInt() and 255 }
    val (a, b, c) = bytes
    return when (address) {
        is Inet4Address -> a in 1..223 && !(a == 100 && b in 64..127) &&
            !(a == 192 && b == 0 && c in listOf(0, 2)) && !(a == 192 && b == 88 && c == 99) &&
            !(a == 198 && (b in 18..19 || b == 51 && c == 100)) && !(a == 203 && b == 0 && c == 113)
        is Inet6Address -> a in 0x20..0x3f && !(a == 0x20 && b == 0x02) &&
            !(a == 0x20 && b == 0x01 && (c < 2 || c == 0x0d && bytes[3] == 0xb8))
        else -> false
    }
}
