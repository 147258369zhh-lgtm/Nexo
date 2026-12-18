package io.github.mangi.nexo.agent.gateway

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

internal object NexoGatewayNetwork {
    fun loopbackUrl(port: Int): String = "http://127.0.0.1:$port/v1"

    fun lanUrls(port: Int): List<String> = privateIpv4Addresses().map { "http://$it:$port/v1" }

    fun allowedHost(
        authority: String,
        port: Int,
        allowLan: Boolean,
        lanAddresses: Set<String> = privateIpv4Addresses(),
    ): Boolean {
        val separator = authority.lastIndexOf(':')
        if (separator <= 0 || authority.substring(separator + 1).toIntOrNull() != port) return false
        val host = authority.substring(0, separator).lowercase()
        if (host == "localhost" || host == "127.0.0.1") return true
        return allowLan && host in lanAddresses
    }

    private fun privateIpv4Addresses(): Set<String> = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptySet()
        Collections.list(interfaces)
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses).asSequence() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .mapTo(linkedSetOf()) { it.hostAddress ?: "" }
            .filterTo(linkedSetOf()) { it.isNotBlank() }
    }.getOrDefault(emptySet())
}
