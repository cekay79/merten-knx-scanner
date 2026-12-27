package de.cekay.mertenknx

import de.cekay.mertenknx.knx.NetworkEnvironmentInspector as Lan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkEnvironmentInspectorTest {
    @Test
    fun `active physical LAN wins even if Ethernet is also connected`() {
        fun rank(active: Boolean = false, vpn: Boolean = false, cellular: Boolean = false,
                 ethernet: Boolean = false, wifi: Boolean = false) =
            Lan.lanPriority(active, vpn, cellular, ethernet, wifi)

        assertNull(rank(active = true, vpn = true, wifi = true))
        assertNull(rank(active = true, vpn = true, ethernet = true))
        assertNull(rank(active = true, cellular = true, wifi = true))
        assertNull(rank(active = true))
        assertTrue(rank(active = true, wifi = true)!! < rank(ethernet = true)!!)
        assertTrue(rank(ethernet = true)!! < rank(wifi = true)!!)
    }

    @Test
    fun `fallback rejects tunnels mobile and unknown interfaces`() {
        assertEquals("WLAN", Lan.fallbackTransport("wlan0"))
        assertEquals("Ethernet", Lan.fallbackTransport("eth1"))
        for (name in listOf("tun0", "rmnet_data0", "ccmni1", "v4-rmnet0", "lo", "dummy0", "wg0", "veth0")) {
            assertNull(name, Lan.fallbackTransport(name))
        }
    }

    @Test
    fun `manual target must be one private or link local IPv4 literal`() {
        for (ip in listOf("10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.1.50", "169.254.12.3")) {
            assertTrue(ip, Lan.isValidTargetIpv4(ip))
            assertEquals(ip, Lan.intToIpv4(Lan.ipv4ToInt(ip)!!))
        }
        for (ip in listOf(
            "0.0.0.0", "127.0.0.1", "172.15.1.1", "172.32.0.1", "192.169.1.1",
            "224.0.23.12", "255.255.255.255", "8.8.8.8", "192.168.1.256",
            "10.1", "10.0.0.01", "10.0.+1.2", "10.-0.0.1", "10.0..1", "10.0.0.1 ",
            "10.0.0.1:3671", "10.0.0.1/24", "gateway.local", "::1", "１０.0.0.1"
        )) {
            assertFalse(ip, Lan.isValidTargetIpv4(ip))
        }
    }

    @Test
    fun `subnet comparison uses the real prefix even when automatic checks are bounded`() {
        val local = "192.168.178.42"
        assertTrue(Lan.isInSubnet(local, 23, "192.168.179.10"))
        assertFalse(Lan.isInSubnet(local, 24, "192.168.179.10"))
        assertFalse(Lan.isInSubnet(local, 23, "192.168.1.50"))
        assertTrue(Lan.isInSubnet(local, 25, "192.168.178.126"))
        assertFalse(Lan.isInSubnet(local, 25, "192.168.178.129"))
        assertEquals("192.168.178.0/23", Lan.computeNetworkCidrLabel(local, 23))
        assertEquals("192.168.179.255", Lan.computeBroadcastIpv4(local, 23))
        val hosts = Lan.computeSubnetHostIps(local, 23)
        assertEquals(253, hosts.size)
        assertTrue(hosts.all { it.startsWith("192.168.178.") })
        assertEquals(listOf("192.168.178.41"), Lan.computeSubnetHostIps(local, 30))
    }

    @Test
    fun `host routes and invalid prefixes never create additional broadcast or host targets`() {
        val local = "192.168.178.42"
        for (prefix in listOf(-1, 0, 31, 32, 33)) {
            assertEquals("255.255.255.255", Lan.computeBroadcastIpv4(local, prefix))
            assertTrue(Lan.computeSubnetHostIps(local, prefix).isEmpty())
        }
        assertTrue(Lan.isInSubnet(local, 31, "192.168.178.43"))
        assertFalse(Lan.isInSubnet(local, 32, "192.168.178.43"))
        assertTrue(Lan.isInSubnet(local, 32, local))
        assertFalse(Lan.isInSubnet(local, 33, local))
        assertFalse(Lan.isInSubnet(local, 24, "bad"))
        assertEquals("0.0.0.0/0", Lan.computeNetworkCidrLabel(local, 0))
        assertEquals("192.168.178.42/32", Lan.computeNetworkCidrLabel(local, 32))
        assertTrue(Lan.computeSubnetHostIps("203.0.113.1", 24).isEmpty())
    }
}
