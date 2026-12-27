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

    fun inspectActiveLan(context: Context): ResolvedLanBinding {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            // Prefer Ethernet first (e.g., USB-C Ethernet adapter in distribution cabinet), then Wi-Fi
            val candidateNetworks = buildList {
                @Suppress("DEPRECATION")
                cm.allNetworks.forEach { net ->
                    val caps = cm.getNetworkCapabilities(net) ?: return@forEach
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        add(0, net to "Ethernet")
                    } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        add(net to "WLAN")
                    }
                }
            }

            for ((net, transportLabel) in candidateNetworks) {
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
        val ipv4Link = linkProps.linkAddresses.firstOrNull { la ->
            val addr = la.address
            addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress
        } ?: linkProps.linkAddresses.firstOrNull { la ->
            val addr = la.address
            addr is Inet4Address && !addr.isLoopbackAddress
        } ?: return null

        val inet4 = ipv4Link.address as Inet4Address
        val ipStr = inet4.hostAddress ?: return null
        val prefix = ipv4Link.prefixLength.coerceIn(8, 32)
        val ifaceName = linkProps.interfaceName ?: "wlan0"
        val netIf = runCatching { NetworkInterface.getByName(ifaceName) }.getOrNull()
            ?: runCatching { NetworkInterface.getByInetAddress(inet4) }.getOrNull()

        val gateway = linkProps.routes
            .mapNotNull { it.gateway }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isAnyLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress ?: guessDefaultGateway(ipStr)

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

    private fun inspectViaJavaInterfaces(): ResolvedLanBinding {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList())

        for (nif in interfaces) {
            val usable = runCatching { nif.isUp && !nif.isLoopback && !nif.isPointToPoint }.getOrDefault(false)
            if (!usable) continue
            val name = nif.name.orEmpty()
            if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun")) continue

            for (ia in nif.interfaceAddresses) {
                val addr = ia.address
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ipStr = addr.hostAddress ?: continue
                    val prefix = ia.networkPrefixLength.toInt().let { if (it in 8..32) it else 24 }
                    val transport = if (name.startsWith("eth")) "Ethernet" else "WLAN"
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
                            gatewayIpv4 = guessDefaultGateway(ipStr)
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
        val parts = ip.trim().split(".")
        if (parts.size != 4) return null
        var acc = 0
        for (p in parts) {
            val octet = p.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            acc = (acc shl 8) or octet
        }
        return acc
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
        val ipInt = ipv4ToInt(localIp) ?: return "255.255.255.255"
        val clamped = prefixLength.coerceIn(8, 30)
        val mask = if (clamped == 0) 0 else (-1 shl (32 - clamped))
        val broadcast = (ipInt and mask) or mask.inv()
        return intToIpv4(broadcast)
    }

    fun computeNetworkCidrLabel(localIp: String, prefixLength: Int): String {
        val ipInt = ipv4ToInt(localIp) ?: return "$localIp/$prefixLength"
        val clamped = prefixLength.coerceIn(8, 32)
        val mask = if (clamped == 32) -1 else (-1 shl (32 - clamped))
        val net = ipInt and mask
        return "${intToIpv4(net)}/$clamped"
    }

    /**
     * Computes unicast target hosts in the active LAN subnet.
     * For prefixes wider than /24 (e.g., /16 corporate LAN), scopes the active sweep to the local /24
     * neighborhood around [localIp] (max 254 hosts) so UDP sweeps finish in < 350 ms without flooding.
     */
    fun computeSubnetHostIps(localIp: String, prefixLength: Int): List<String> {
        val ipInt = ipv4ToInt(localIp) ?: return emptyList()
        val effectivePrefix = prefixLength.coerceIn(24, 30)
        val mask = -1 shl (32 - effectivePrefix)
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

    private fun guessDefaultGateway(localIp: String): String {
        val ipInt = ipv4ToInt(localIp) ?: return "-"
        val net24 = ipInt and (-1 shl 8)
        return intToIpv4(net24 or 1)
    }
}
