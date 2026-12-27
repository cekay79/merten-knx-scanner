# Merten KNX Scanner

Android-App für die lokale Suche und Diagnose von KNX/IP-Schnittstellen, insbesondere Merten und Schneider Electric InSideControl MEG6500-0113 und MTN6500-0113. Die Suche braucht weder ein ETS-Projekt noch die frühere App-Konfiguration.

## InSideControl nach einem Routerwechsel finden

1. Das Smartphone mit dem Heim-WLAN verbinden. WLAN und Ethernet-Anschluss des Gateways müssen für die lokale Multicast-Suche zur selben Multicast-Domäne gehören. Die sichtbaren LEDs für LAN und KNX geben Hinweise auf Verbindung und Busspannung.
2. Unter **Anlagen** die Suche zunächst ohne Ziel-IP abschließen lassen. Nach der wiederholten Anfrage wartet die App zehn Sekunden auf Antworten. Die Prüfung gefundener Controller kann etwas länger dauern.
3. Meldet sich ein Gerät mit einer IP außerhalb des angezeigten Subnetzes, zeigt die App die Adresse und einen Hinweis. Beispiel: Ein Smartphone mit `192.168.178.42/24` empfängt eine Antwort von `192.168.1.20`. Eine abweichende Adresse kann von einer alten statischen Einstellung stammen. Ob die Adresse tatsächlich fest vergeben ist, lässt sich nur bei entsprechenden Gerätedaten bestimmen.
4. Eine bekannte private Geräteadresse kann unter **+ KNX-IP** zusätzlich geprüft werden. **Heimrouter** bezeichnet den Router des Heimnetzes. Die App richtet keine Routen ein und ändert keine Adressen.
5. Mit **Tunnel-Test** lässt sich die direkte Erreichbarkeit gesondert prüfen. Bei fehlendem Rückweg die Netzkonfiguration prüfen lassen. Eine Antwort über die Gruppe allein beweist keine nutzbare Tunnelverbindung.

## Diagnose lesen

| Anzeige | Bedeutung |
| --- | --- |
| Gesendet und Fehler | Erfolgreiche und fehlgeschlagene Sendeaufrufe der KNX-Sockets. Eine erfolgreiche Übergabe an Android garantiert keine Zustellung. |
| UDP-Eingang | Empfangene Datagramme auf den KNX-Sockets, ohne eigene Echos. |
| KNX gültig | Verarbeitete Such- und Beschreibungsantworten. Ein Gateway kann mehrfach antworten. |
| Verworfen | Ungültige Antworten, unbrauchbare Endpunkte oder nicht lesbare Pakete. |
| Sonstiger Verkehr | Andere KNX-Dienste, etwa Routing-Telegramme. |
| Gruppenport | Gültige Antworten am lokalen UDP-Port 3671. Ein erfolgreicher Gruppenbeitritt garantiert keine Weiterleitung durch den Access Point. |
| Controller-Hinweise | Hinweise aus mDNS, SSDP oder der gezielten TCP-/HTTP-Prüfung ohne bestätigte KNX-Antwort. |
| Gespeicherte Geräte | Lokal oder in der Cloud gespeicherte Einträge ohne Bestätigung im aktuellen Lauf. |

Unter **OTA & Cloud → Diagnose-Protokoll** stehen das gewählte Interface, das Subnetz und die Scanstatistik. Fehler enthalten den betroffenen Schritt und nach Möglichkeit die Fehlerklasse. Das Protokoll enthält lokale Netzwerkdaten. Vor dem Teilen prüfen.

## Suchverfahren und Grenzen

- Der Scanner wählt ein physisches WLAN oder Ethernet mit IPv4. Er bevorzugt das aktive LAN und schließt VPN- und Mobilfunknetze bei der Auswahl aus.
- Die klassische KNXnet/IP-Suche sendet an `224.0.23.12:3671`. Zusätzlich zur lokalen Rückantwortadresse setzt sie nach erfolgreichem Gruppenbeitritt die Multicastgruppe als Antwortadresse im HPAI ein (ISO 22510, Abschnitt 5.2.4.2). Der Route-Back-Wert `0.0.0.0:0` hat eine andere Bedeutung. Er fordert eine Antwort an den Absender an.
- Ein Gateway im selben LAN kann so auch dann antworten, wenn seine alte IP-Konfiguration die direkte Rückantwort verhindert. Filtert das WLAN Multicast, trennt ein VLAN die Geräte oder unterstützt das Gateway die Gruppenantwort nicht, ist die Erkennung auf diesem Weg nicht garantiert.
- Ergänzend nutzt die App KNXnet/IP Core v2 und KNX-Beschreibungsanfragen im privaten lokalen Netz. Die direkten automatischen Abfragen bleiben auf das lokale /24 oder ein kleineres Netz begrenzt. Das echte Präfix bestimmt, ob ein Treffer als außerhalb des Subnetzes gilt. Es gibt keinen allgemeinen Portscan oder automatischen Durchlauf fremder IP-Netze.
- Das Modell ist eine Einschätzung aus Name, Artikelkennung und Herstellerdaten. Ein MAC-Präfix oder ein einzelner OEM-Code belegt keine Marke. Der Parser wertet unter anderem DIB `0x07` für Tunnelkanäle und DIB `0x08` für erweiterte Geräteinformationen aus. Fehlende optionale Felder bleiben unbekannt.

Der Busmonitor zeigt empfangene Gruppentelegramme über Tunneling oder Routing an. Die Suche schreibt keine Gruppenwerte. Für den Export gibt es einen Gerätebericht und eine Home-Assistant-Vorlage. Inventar und Diagnoseprotokolle können bei Anmeldung mit Firestore synchronisiert werden.

## Entwicklung und Tests

Die App verwendet Kotlin, Jetpack Compose, JDK 17 und Android SDK 35. Für einen regulären lokalen Build wird die eigene, von Git ausgeschlossene `app/google-services.json` benötigt.

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Der Workflow **Android checks** erstellt ausschließlich für den Build auf dem Runner eine Firebase-Platzhalterdatei. Er führt JVM-Tests mit synthetischen Telegrammen aus und kompiliert die Debug-App. Er veröffentlicht keine APK, verwendet keine privaten Signaturschlüssel und verändert den Branch `ota` nicht.

### Prüfung mit echter Hardware

- Ein normal erreichbares Gerät sollte als ein Gateway erscheinen, auch wenn mehrere Antworten eintreffen.
- Bei einer abweichenden statischen IP die angezeigte Adresse, den Gruppenempfang und den Hinweis zum Subnetz kontrollieren.
- Bei ausgebliebenen Antworten zuerst die Diagnosezähler und die LAN-Verbindung überprüfen. Eine gespeicherte Anlage muss als unbestätigt gekennzeichnet bleiben.
- Die Suche abbrechen und neu starten. Auch nach dem Neustart muss der Beitritt zur Multicastgruppe möglich sein.

Weitere Informationen bieten die [Merten-Applikationsbeschreibung](https://www.merten.de/fileadmin/import/files/merten/knx_applikationsbeschreibung/MEG6500-0113_SW_2013_14_DE.pdf) und die [InSideControl-Produktseite](https://www.merten.de/produkt/mtn6500-0113-insidecontrol-gateway.html).

## Signiertes OTA-Update

Für die Veröffentlichung auf dem bestehenden Branch `ota` verwendet GitHub Actions die Repository-Secrets `ANDROID_KEYSTORE_BASE64` (bisherige `keystore/cekay-dev.jks`) und `GOOGLE_SERVICES_JSON_BASE64` (passende `app/google-services.json`). Beide Dateien jeweils als Base64 kodieren. Abweichende Signiereinstellungen können als `CEKAY_KEYSTORE_PASSWORD`, `CEKAY_KEY_ALIAS` und `CEKAY_KEY_PASSWORD` hinterlegt werden. Private Dateien und Passwörter gehören ausschließlich in die lokale Buildumgebung oder die Actions-Secrets.

Für ein Update `versionCode` erhöhen, `versionName` und `ota-notes.txt` aktualisieren. **Publish signed OTA** auf `main` manuell starten oder beim Push der Gradle-Änderung auf `main` das Kennzeichen `[ota]` in die Commit-Nachricht aufnehmen. Nach erfolgreichen Tests und Release-Build prüft der Publisher mit Android Build Tools die Paket-ID, die Version und das Signaturzertifikat beider APKs. APK und Manifest erscheinen gemeinsam in einem Folgecommit auf `ota`. Bei fehlenden Secrets oder abweichender Signatur bleibt der Kanal unverändert.
