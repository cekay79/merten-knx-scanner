package de.cekay.mertenknx.logging

private val clock = Regex("""[0-9]{2}:[0-9]{2}:[0-9]{2}""")
private val discoveryCounts = Regex(
    """Gesendet [0-9]+, Sendefehler [0-9]+, UDP [0-9]+, KNX [0-9]+, verworfen [0-9]+, """ +
        """sonstige [0-9]+, Gruppenempfang [0-9]+, Gruppenanfrage (?:true|false)\."""
)

/** The local logger prepends entries. Keep their order across midnight and tied timestamps. */
internal fun diagnosticText(logs: List<DebugLogEntry>, version: String): String = buildString {
    appendLine("Merten KNX Scanner $version · App-Diagnose")
    appendLine("Ortszeit\tStufe\tBereich\tKurzmeldung")
    for (entry in logs.asReversed()) {
        val summary = entry.safeSummary() ?: continue
        append(entry.timestampLabel.takeIf(clock::matches) ?: "--:--:--").append('\t')
        append(entry.level.name).append('\t').append(entry.tag).append('\t').appendLine(summary)
    }
}

// Messages can contain gateway names, IPs, URLs and exception details. Export only
// known event types and strictly formatted counters, never free text or traces.
private fun DebugLogEntry.safeSummary(): String? = when (tag) {
    "Startup" -> "App gestartet"
    "CrashRecovery" -> "Absturz beim vorherigen Start"
    "Discovery" -> when {
        message.startsWith("KNX-Suche auf ") -> "KNX-Suche gestartet"
        message.startsWith("Kein WLAN oder Ethernet mit IPv4.") -> "Kein WLAN oder Ethernet mit IPv4"
        message.startsWith("Netzwerkauswahl fehlgeschlagen") -> "Netzwerkauswahl fehlgeschlagen"
        message.startsWith("Suche fehlgeschlagen") -> "Suche fehlgeschlagen"
        else -> discoveryCounts.find(message)?.value ?: "KNX-Suche"
    }
    "TunnelTest" -> when {
        level == LogLevel.INFO && message.contains("Tunnel-Handshake OK") -> "Tunnel-Handshake OK"
        message.startsWith("Kein Zugriff") -> "Kein Zugriff"
        message.contains(": Timeout") -> "Zeitüberschreitung"
        else -> "Tunneltest"
    }
    "OTA" -> when {
        message.startsWith("Neues Build verfügbar") -> "Update verfügbar"
        message.startsWith("Aktuellstes Build ist installiert") -> "App aktuell"
        message.startsWith("OTA Download Fehler") -> "Download fehlgeschlagen"
        else -> "Update-Prüfung"
    }
    "CloudInventory" -> "Cloud-Inventar"
    "CloudClear" -> "Cloud-Protokoll löschen"
    else -> null // Includes Auth and any future, unreviewed sources.
}
