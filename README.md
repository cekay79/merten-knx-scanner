# Merten KNX Scanner (`de.cekay.mertenknx`)

Native Android-App (Kotlin 2.0 + Jetpack Compose Material 3) zur **automatischen Netzwerk-Erkennung und Diagnose von Merten / Schneider Electric KNX-Anlagen**.

## Funktionsumfang

1. **Automatische 4-Stufen Merten KNX-Erkennung beim App-Start**:
   - **Stufe 1 — KNXnet/IP Multicast & Broadcast (`224.0.23.12:3671`)**: Sendet sowohl klassische `SEARCH_REQUEST` (`0x0201`) als auch `SEARCH_REQUEST_EXTENDED` (`0x020B`, KNXnet/IP Core v2 / KNX IP Secure) inkl. `WifiManager.MulticastLock` und direktem WLAN-/Ethernet-`Network`-Binding.
   - **Stufe 2 — Multicast-Bypass Subnetz-Unicast (`DESCRIPTION_REQUEST` `0x0203`)**: Prüft alle Hosts im lokalen `/24`-Subnetz direkt per Unicast auf UDP `3671` — findet Merten KNX/IP-Router und Schnittstellen selbst dann zuverlässig, wenn WLAN-Router/Mesh-Repeater IGMP-Multicast filtern.
   - **Stufe 3 — Erweiterte DIB- & Hardware-Analyse**: Liest Physikalische KNX-Adresse (`Area.Line.Device`), Topologie-Rolle (Bereichskoppler / Linienkoppler / IP-Schnittstelle), MAC-OUI, KNX-Seriennummer-Herstellercode (`0x000C` Merten, `0x0064` Schneider Electric, `0x00C5` Weinzierl REG-K OEM, `0x015B` Wiser/spaceLYnk OEM), Programmiermodus-LED, TP1-Busspannung sowie freie/belegte Tunnel-Kanäle (`DIB 0x07` / `0x08`) aus.
   - **Stufe 4 — Smart-Controller & Web-UI Erkennung**: Erkennt Merten / Schneider **Wiser for KNX (`homeLYnk`)**, **`spaceLYnk`**, **InsideControl IP-Gateways** und eingebettete Router-Weboberflächen über SSDP, mDNS (`_knx._tcp.`), TCP `3671` und HTTP-Banner.
2. **1-Tap Tunnel-Handshake-Test**: Prüft unterbrechungsfrei per `CONNECT_REQUEST` (`0x0205`) → `DISCONNECT_REQUEST` (`0x0209`), ob ein Tunneling-Kanal frei ist und misst die Antwortzeit in Millisekunden.
3. **100% Read-Only Live KNX Bus-Monitor**: Zeigt Live-Gruppentelegramme (`cEMI L_Data.ind`, z. B. Merten Wandtaster `EIN/AUS`, Dimmer `%`, Raumthermostate `DPT 9.001 °C`) über Tunneling oder IP-Routing-Multicast in Echtzeit an — ohne jemals Schreibbefehle auf den Bus zu senden.
4. **Bericht & Home-Assistant YAML-Export**: Kopiert alle Parameter inkl. fertiger `knx:` YAML-Konfiguration mit einem Tipp in die Zwischenablage.
5. **1-Tap In-App OTA Updater & optionales Cloud-Inventar**: Aktualisiert die App direkt über den `ota`-Branch (`cekay79/merten-knx-scanner`) und sichert erkannte Gateways optional in Firestore (`merten-knx-scanner-db`, `europe-west1`).
