package io.github.mangi.nexo.agent.device.wirelessadb

object WirelessAdbEndpointPolicy {
    fun serviceMatchesDeviceGuid(serviceName: String, guid: String): Boolean =
        serviceName == guid || serviceName.startsWith("$guid-")
}
