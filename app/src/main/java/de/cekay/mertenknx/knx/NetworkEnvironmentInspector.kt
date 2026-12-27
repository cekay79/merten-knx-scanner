package de.cekay.mertenknx.knx

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface

data class ResolvedLanBinding(
    val network: Network?,
    val networkInterface: NetworkInterface?,
    val localAddress: Inet4Address?,
    val snapshot: LocalLanSnapshot
)

object NetworkEnvironmentInspector {

    // A VPN can advertise the transport of its underlying Wi-Fi or Ethernet.
    // Local control networks can be usable even without validated internet access.
    internal fun lanPriority(
        active: Boolean,
        vpn: Boolean,
        cellular: Boolean,
        ethernet: Boolean,
        wifi: Boolean
    ): Int? = when {
        vpn || cellular || (!ethernet && !wifi) -> null
        active -> 0
        ethernet -> 1
        else -> 2
    }

    fun inspectActiveLan(context: Context): ResolvedLanBinding {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            val active = cm.activeNetwork
            @Suppress("DEPRECATION")
            val networks = (listOfNotNull(active) + cm.allNetworks).distinct()
            val candidates = networks.mapNotNull { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
                val ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                val priority = lanPriority(
                    active = net == active,
                    vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                    cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                    ethernet = ethernet,
                    wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                ) ?: return@mapNotNull null
                Triple(priority, net, if (ethernet) "Ethernet" else "WLAN")
            }.sortedBy { it.first }

            for ((_, net, transportLabel) in candidates) {
                val linkProps = cm.getLinkProperties(net) ?: continue
                val resolved = extractIpv4FromLinkProperties(net, transportLabel, linkProps)
                if (resolved != null) return resolved
            }
        }

        // Fallback: Enumerate Java NetworkInterfaces directly (e.g. Hotspot / static Wi-Fi without CM link)
        return inspectViaJavaInterfaces()
    }

    private fun extractIpv4FromLinkProperties(
        network: Network,
        transportLabel: String,
        linkProps: LinkProperties
    ): ResolvedLanBinding? {
        val ipv4Link = linkProps.linkAddresses.filter { la ->
            val addr = la.address
            addr is Inet4Address && !addr.isLoopbackAddress && !addr.isAnyLocalAddress &&
                !addr.isMulticastAddress && la.prefixLength in 0..32
        }.minByOrNull { it.address.isLinkLocalAddress } ?: return null

        val inet4 = ipv4Link.address as Inet4Address
        val ipStr = inet4.hostAddress ?: return null
        val prefix = ipv4Link.prefixLength
        val netIf = linkProps.interfaceName?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() }
            ?: runCatching { NetworkInterface.getByInetAddress(inet4) }.getOrNull()
        val ifaceName = linkProps.interfaceName ?: netIf?.name ?: "-"

        val gateway = linkProps.routes
            .filter { it.isDefaultRoute }
            .mapNotNull { it.gateway }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isAnyLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress ?: "-"

        val broadcast = computeBroadcastIpv4(ipStr, prefix)
        val subnetLabel = computeNetworkCidrLabel(ipStr, prefix)

        return ResolvedLanBinding(
            network = network,
            networkInterface = netIf,
            localAddress = inet4,
            snapshot = LocalLanSnapshot(
                isConnectedToLan = true,
                transportLabel = transportLabel,
                interfaceName = ifaceName,
                localIpv4 = ipStr,
                cidrPrefix = prefix,
                subnetCidrLabel = subnetLabel,
                broadcastIpv4 = broadcast,
                gatewayIpv4 = gateway
            )
        )
    }

    // The fallback has no NetworkCapabilities. Do not treat unknown or mobile interfaces as Wi-Fi.
    internal fun fallbackTransport(name: String): String? = when {
        name.matches(Regex("eth[0-9]+")) -> "Ethernet"
        name.matches(Regex("wlan[0-9]+")) -> "WLAN"
        else -> null
    }

    private fun inspectViaJavaInterfaces(): ResolvedLanBinding {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList())

        for (nif in interfaces) {
            val usable = runCatching { nif.isUp && !nif.isLoopback && !nif.isPointToPoint }.getOrDefault(false)
            if (!usable) continue
            val name = nif.name.orEmpty()
            val transport = fallbackTransport(name) ?: continue

            for (ia in nif.interfaceAddresses) {
                val addr = ia.address
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isAnyLocalAddress && !addr.isMulticastAddress) {
                    val ipStr = addr.hostAddress ?: continue
                    val prefix = ia.networkPrefixLength.toInt().takeIf { it in 0..32 } ?: continue
                    return ResolvedLanBinding(
                        network = null,
                        networkInterface = nif,
                        localAddress = addr,
                        snapshot = LocalLanSnapshot(
                            isConnectedToLan = true,
                            transportLabel = transport,
                            interfaceName = name,
                            localIpv4 = ipStr,
                            cidrPrefix = prefix,
                            subnetCidrLabel = computeNetworkCidrLabel(ipStr, prefix),
                            broadcastIpv4 = computeBroadcastIpv4(ipStr, prefix),
                            gatewayIpv4 = "-"
                        )
                    )
                }
            }
        }

        return ResolvedLanBinding(
            network = null,
            networkInterface = null,
            localAddress = null,
            snapshot = LocalLanSnapshot(
                isConnectedToLan = false,
                transportLabel = "Kein WLAN/LAN verbunden",
                interfaceName = "-",
                localIpv4 = "0.0.0.0",
                cidrPrefix = 24,
                subnetCidrLabel = "-",
                broadcastIpv4 = "255.255.255.255",
                gatewayIpv4 = "-"
            )
        )
    }

    fun ipv4ToInt(ip: String): Int? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        var acc = 0
        for (p in parts) {
            if (p.length !in 1..3 || p.any { it !in '0'..'9' } || (p.length > 1 && p[0] == '0')) return null
            val octet = p.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            acc = (acc shl 8) or octet
        }
        return acc
    }

    /** A single canonical IPv4 address in a private or link-local range. */
    fun isValidTargetIpv4(ip: String): Boolean {
        val address = ipv4ToInt(ip) ?: return false
        val first = address ushr 24
        val second = (address ushr 16) and 0xFF
        return first == 10 ||
            (first == 172 && second in 16..31) ||
            (first == 192 && second == 168) ||
            (first == 169 && second == 254)
    }

    private fun subnetMask(prefix: Int): Int = if (prefix == 0) 0 else -1 shl (32 - prefix)

    fun isInSubnet(localIp: String, prefixLength: Int, address: String): Boolean {
        if (prefixLength !in 0..32) return false
        val local = ipv4ToInt(localIp) ?: return false
        val target = ipv4ToInt(address) ?: return false
        val mask = subnetMask(prefixLength)
        return (local and mask) == (target and mask)
    }

    fun intToIpv4(value: Int): String {
        return "${(value ushr 24) and 0xFF}." +
            "${(value ushr 16) and 0xFF}." +
            "${(value ushr 8) and 0xFF}." +
            "${value and 0xFF}"
    }

    fun ipv4ToBytes(ip: String): ByteArray? {
        val intVal = ipv4ToInt(ip) ?: return null
        return byteArrayOf(
            ((intVal ushr 24) and 0xFF).toByte(),
            ((intVal ushr 16) and 0xFF).toByte(),
            ((intVal ushr 8) and 0xFF).toByte(),
            (intVal and 0xFF).toByte()
        )
    }

    fun computeBroadcastIpv4(localIp: String, prefixLength: Int): String {
        // The discovery engine skips this sentinel. /31 and /32 have no directed broadcast.
        if (prefixLength !in 8..30) return "255.255.255.255"
        val ipInt = ipv4ToInt(localIp) ?: return "255.255.255.255"
        val mask = subnetMask(prefixLength)
        val broadcast = (ipInt and mask) or mask.inv()
        return intToIpv4(broadcast)
    }

    fun computeNetworkCidrLabel(localIp: String, prefixLength: Int): String {
        if (prefixLength !in 0..32) return "-"
        val ipInt = ipv4ToInt(localIp) ?: return "-"
        val net = ipInt and subnetMask(prefixLength)
        return "${intToIpv4(net)}/$prefixLength"
    }

    /**
     * Computes unicast target hosts in the active LAN subnet.
     * For prefixes wider than /24 (e.g., /16 corporate LAN), scopes the active sweep to the local /24
     * neighborhood around [localIp] (max 254 hosts).
     */
    fun computeSubnetHostIps(localIp: String, prefixLength: Int): List<String> {
        if (prefixLength !in 8..30 || !isValidTargetIpv4(localIp)) return emptyList()
        val ipInt = ipv4ToInt(localIp) ?: return emptyList()
        val mask = subnetMask(maxOf(prefixLength, 24))
        val networkAddr = ipInt and mask
        val broadcastAddr = networkAddr or mask.inv()

        val hosts = ArrayList<String>(254)
        var cur = networkAddr + 1
        while (cur < broadcastAddr && hosts.size < 254) {
            if (cur != ipInt) {
                hosts.add(intToIpv4(cur))
            }
            cur++
        }
        return hosts
    }

}
