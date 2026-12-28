package de.cekay.mertenknx.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticLogTest {
    @Test
    fun reversesNewestFirstEntriesEvenAtMidnightAndWithEqualTimes() {
        val logs = listOf(
            entry("TunnelTest", "Router (192.168.1.1): Tunnel-Handshake OK (15 ms)", "00:00:00"),
            entry("Discovery", "KNX-Suche auf wlan0 (192.168.1.2)", "00:00:00"),
            entry("Startup", "Merten KNX Scanner gestartet auf Telefon", "23:59:59")
        )
        val text = diagnosticText(logs, "1.5.0")
        assertTrue(text.startsWith("Merten KNX Scanner 1.5.0 · App-Diagnose"))
        assertEquals(listOf(
            "23:59:59\tINFO\tStartup\tApp gestartet",
            "00:00:00\tINFO\tDiscovery\tKNX-Suche gestartet",
            "00:00:00\tINFO\tTunnelTest\tTunnel-Handshake OK"
        ), text.trimEnd().lines().drop(2))
    }

    @Test
    fun preservesOnlyDiscoveryCountersWithoutNetworkOrErrorDetails() {
        val stats = "Gesendet 12, Sendefehler 1, UDP 4, KNX 2, verworfen 2, " +
            "sonstige 0, Gruppenempfang 1, Gruppenanfrage true."
        val message = "Keine KNX-Antwort auf wlan0 (10.0.0.0/24). $stats Fehler: fe80::1"
        val log = entry("Discovery", message).copy(level = LogLevel.WARN)
        assertEquals("12:00:00\tWARN\tDiscovery\t$stats", diagnosticText(listOf(log), "1.5.0")
            .trimEnd().lines().last())
    }

    @Test
    fun dropsAuthAndUnknownSourcesAndDoesNotCopyFreeTextOrTraces() {
        val logs = listOf(
            entry("Auth", "user@example.com"),
            entry("SecretTag", "secret"),
            entry("OTA", "OTA Download Fehler: https://example.com?token=secret"),
            entry("CrashRecovery", "secret", "12:01:00\nsecret").copy(
                level = LogLevel.CRASH, id = "secret", stackTrace = "secret"
            ),
            entry("Discovery", "Gesendet 5, Sendefehler 192.168.0.1")
        )
        val text = diagnosticText(logs, "1.5.0")
        assertEquals(5, text.trimEnd().lines().size)
        assertTrue(text.contains("--:--:--\tCRASH\tCrashRecovery\tAbsturz beim vorherigen Start"))
        listOf("Auth", "example.com", "secret", "192.168", "token").forEach {
            assertFalse(text.contains(it, ignoreCase = true))
        }
    }

    private fun entry(tag: String, message: String, time: String = "12:00:00") =
        DebugLogEntry(level = LogLevel.INFO, tag = tag, message = message, timestampLabel = time)
}
