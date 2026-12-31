# Gerstmayr Residence Controller

Android-App zum Finden, Anlernen und Bedienen von KNX-Funktionen über eine lokale KNX/IP-Schnittstelle, insbesondere Merten und Schneider Electric InSideControl MEG6500-0113 und MTN6500-0113. Die Suche braucht weder ein ETS-Projekt noch die frühere App-Konfiguration.

## Bedienen ab 1.8.0

Die App öffnet die weiße **Zuhause**-Übersicht. **Verbinden** startet die Steuerverbindung und die Statusabfrage. Das Öffnen der App schaltet keine Leuchten und ändert keinen Sollwert. Bei einer laufenden Aufnahme führt **Zur Sitzung** direkt zum Lernmodus.

Ab **1.9.1** kannst du die Raumliste in **Zuhause** am oberen Rand nach unten ziehen und loslassen. Bei bestehender Verbindung startet die gleiche Statusabfrage wie mit **Aktualisieren**. Sonst verbindet sich die App zuerst mit dem ausgewählten Gateway und liest die Werte einmal aus. Während einer Lesesitzung, beim Laden, Verbinden, Aktualisieren oder Senden startet die Geste keine weitere Aktion. Die Wischgeste schaltet keine Geräte.

Über das **Zahnrad oben rechts → Experten** erreichst du **Alle Funktionen**, **Anlagen**, **Live-Bus**, **Lernen** und **OTA & Cloud**. Dort kannst du auch das Gateway wechseln. Der Zurück-Pfeil in den Werkzeugen oder die Android-Zurück-Geste führt zur Übersicht. Beim Wechsel aus der Bedienung in ein anderes Werkzeug endet die Steuerverbindung. Eine aktive Lesesitzung läuft weiter.

Die Übersicht zeigt die Bereiche in dieser Reihenfolge, auf breiten Displays zeilenweise in zwei Spalten.

1. Wohnzimmer & Küche mit einem Istwert, einem Regler und zwei getrennten Lichtschaltern
2. Schlafzimmer
3. Flur mit Flur 1 und Flur 2
4. Gäste-WC
5. Bad
6. Arbeitszimmer

Tippe bei **Wohnzimmer & Küche** auf den gemeinsamen Titel für den Bereich mit dem Istwert und auf den jeweiligen Raumnamen beim Licht für die Einzelzuordnung.

### Reglerzuordnung prüfen

Unter **Zuhause → Zahnrad → Reglerzuordnung** siehst du die ausgewählten Räume und Gruppenadressen für Solltemperatur, Verschiebung, Isttemperatur und Heizstellwert. Ein Warnsymbol weist auf konkurrierende Reglerzuordnungen oder eine Verschiebung ohne Sollwert hin. Der Dialog verwendet den vorhandenen Datenstand. Er fragt den Bus nicht ab und ändert weder die Verbindung noch Zuordnungen oder Schreibfreigaben.

- Schon ein Sollwert oder eine Verschiebung im Wohnzimmer gibt dem Wohnzimmer Vorrang. Erst wenn dort beides fehlt, kommt der Küchenregler zum Zug. Die weiteren Adressen bleiben gespeichert und sind als **Nicht verwendet** gekennzeichnet.
- Eine Verschiebung ohne Sollwert im selben Raum bleibt gesperrt, auch wenn in der Küche ein vollständiges Paar vorliegt. Ein absoluter Sollwert kann dagegen allein verwendet werden. Die Auswahl sagt nichts über eine Schreibfreigabe aus.
- Beim Istwert hat das Wohnzimmer Vorrang, beim Heizstellwert der Raum des ausgewählten Reglers. Fehlt die jeweilige Zuordnung, kann der andere Raum den Anzeigewert liefern. Die Lichtschalter bleiben getrennt.

## Lerndaten lokal sichern und wiederherstellen

1. **Zahnrad → Lernen** öffnen, die KNX-Schnittstelle wählen und eine laufende Aufnahme beenden.
2. Unter **Gruppenadressen → Sichern und wiederherstellen** mit **Sicherung speichern** eine lokale JSON-Datei anlegen. Die Datei enthält Gruppenstatistiken mit letzten Werten und Absendern, Funktionsnamen, Raumzuordnungen, Rückmeldeadressen und Reglerprofile. Sie ist unverschlüsselt. Geschützt aufbewahren und nur vertrauenswürdige Dateien öffnen.
3. Auf dem Zielgerät dieselbe Schnittstelle wählen und **Sicherung öffnen** antippen. Die Vorschau zeigt Datum, Umfang, Änderungen, Konflikte und die Anzahl der zu widerrufenden Freigaben. **Abbrechen** lässt den Bestand unverändert. Nach Änderungen seit der Vorschau muss die Datei erneut geprüft werden.
4. **Ergänzen** fügt neue Einträge hinzu. Bereits vorhandene Beobachtungen behalten ihre Werte und Zähler. Widersprüche bei Adressen, Funktionen oder Raumplätzen, neu konkurrierende Regler in Wohnzimmer und Küche sowie überschrittene Kapazitäten sperren das Ergänzen.
5. **Ersetzen … → Jetzt ersetzen** übernimmt den gesamten Dateistand für diese Schnittstelle. Vorher eine eigene Sicherung anlegen. Die Vorschau weist auf entfallende Zuordnungen hin.

**Beide Importarten widerrufen alle lokalen Schreibfreigaben der ausgewählten Schnittstelle**, auch für unveränderte Adressen. Offene Lernvorschläge und Bestätigungen von Sollwertverschiebungen entfallen. Adressen und Datenpunkttypen prüfen und bei Bedarf über **Zahnrad → Alle Funktionen → Freigeben** einzeln neu bestätigen. Der Import sendet keine Telegramme.

### Dateiformat und Sicherheitsgrenze

Das UTF-8-Format enthält `format` mit dem Wert `de.cekay.mertenknx.inventory`, `version` als Ganzzahl 1, `createdAt` als UTC-Zeitpunkt, `gateway` und `inventory` mit `groups`, `assignments` und `bindings`. Der Gateway-Fingerabdruck (SHA-256 von `controlKey()`, Base64url ohne Padding) schützt vor Verwechslungen. Er ist keine Signatur. Bei abweichender Gerätekennung, auch bei einer geänderten IP als Ersatzkennung, wird der Import abgelehnt. Die App fordert im Android-Dateidialog lokale Speicherorte an und lädt die Sicherung nicht automatisch hoch.

Nur die private Inventardatei in `noBackupFilesDir` darf beim normalen App-Start geprüfte Freigaben laden. Ein Export enthält weder `controlKind` noch `controlGateway` oder `confirmedShift`. Eingeschleuste Freigabefelder werden vor dem Einlesen entfernt und in der Vorschau gezählt. Der Import verwirft die Freigaben zusätzlich beim Dekodieren und vor dem Speichern. Es gelten 2 MiB pro Datei, 512 Beobachtungen und 4096 Funktionen. Benannte Funktionen bleiben auch ohne Beobachtungen erhalten. Unversionierte Inventardateien, unbekannte Versionen, doppelte Schlüssel, ungültige Zuordnungen und unvollständige Reglerpaare werden abgewiesen.

## InSideControl nach einem Routerwechsel finden

1. Das Smartphone mit dem Heim-WLAN verbinden. WLAN und Ethernet-Anschluss des Gateways müssen für die lokale Multicast-Suche zur selben Multicast-Domäne gehören. Die sichtbaren LEDs für LAN und KNX geben Hinweise auf Verbindung und Busspannung.
2. Unter **Anlagen** die Suche zunächst ohne Ziel-IP abschließen lassen. Nach der wiederholten Anfrage wartet die App zehn Sekunden auf Antworten. Die Prüfung gefundener Controller kann etwas länger dauern.
3. Meldet sich ein Gerät mit einer IP außerhalb des angezeigten Subnetzes, zeigt die App die Adresse und einen Hinweis. Beispiel: Ein Smartphone mit `192.168.178.42/24` empfängt eine Antwort von `192.168.1.20`. Eine abweichende Adresse kann von einer alten statischen Einstellung stammen. Ob die Adresse tatsächlich fest vergeben ist, lässt sich nur bei entsprechenden Gerätedaten bestimmen.
4. Eine bekannte private Geräteadresse kann unter **+ KNX-IP** zusätzlich geprüft werden. **Heimrouter** bezeichnet den Router des Heimnetzes. Die App richtet keine Routen ein und ändert keine Adressen.
5. Mit **Tunnel-Test** lässt sich die direkte Erreichbarkeit gesondert prüfen. Bei fehlendem Rückweg die Netzkonfiguration prüfen lassen. Eine Antwort über die Gruppe allein beweist keine nutzbare Tunnelverbindung.

## Status beim Verbinden ab 1.7.0

Öffne **Bedienen → Verbinden**. Sobald der geprüfte Steuerungstunnel steht, fragt die App die gespeicherten Statusadressen nacheinander ab. **Aktualisieren** wiederholt die Abfrage manuell. Tippe auf die Zusammenfassung neben dem Knopf, um je Adresse den Empfang, den letzten beobachteten Wert und dessen Zeit zu sehen.

- **Antwort erhalten** bedeutet, dass die App während der Abfrage eine passende KNX-Leseantwort empfangen hat. Die Bestätigung des Gateways allein genügt dafür nicht.
- **Buswert ohne Leseantwort** bedeutet, dass eine andere Meldung den Wert aktualisiert hat. KNX liefert keine eindeutige Anfragenummer für die Antwort. Die App prüft Gruppenadresse, Werteformat, ein Zeitfenster von 1,5 Sekunden und bei erkannten Reglern die bekannte Quelle für Sollwert und Verschiebung.
- **Keine Rückmeldung** lässt den letzten bekannten Wert samt Empfangszeit stehen. Ein Fragezeichen kennzeichnet einen unbestätigten Lichtzustand. Beim Antippen eines freigegebenen Schalters mit unklarem Zustand wählst du ausdrücklich **Ein** oder **Aus**. Geräte ohne gesetztes Lesen-Flag können weiterhin von sich aus Werte senden.

### Widersprüchliche Lichtwerte ab 1.8.3

Wenn auf der Schaltadresse nach **Ein** eine Leseantwort **Aus** eintrifft, zeigt die Übersicht **Ein?**. Im umgekehrten Fall steht dort **Aus?**. Eine solche Leuchte zählt nicht als sicher eingeschaltet. Tippe auf den Schalter oder die Zusammenfassung neben **Aktualisieren**, um den Schaltbefehl, die Leseantwort und die physikalische Adresse des antwortenden Geräts zu vergleichen. Bei unklarem Zustand wählst du ausdrücklich **Ein** oder **Aus**.

Der Konflikt bleibt bei wiederholter gleicher Antwort auch nach erneutem Verbinden sichtbar. Eine passende Antwort oder ein neues Schalttelegramm löst ihn auf. Die App speichert den Hinweis lokal beim letzten Buswert und sendet dadurch keinen Befehl. Mit einer eigenen **Licht-Rückmeldung** bestimmt diese Adresse den angezeigten Zustand.

### Licht mit eigener Rückmeldeadresse

1. Speichere unter **Lernen** die Schaltadresse und die separate Ein/Aus-Meldung des Aktors jeweils als **Licht schalten** mit unterscheidbaren Namen. Vergib für die Rückmeldung keine Schreibfreigabe. Prüfe die Zuordnung durch wiederholtes Schalten am Wandtaster.
2. Tippe unter **Bedienen** auf den Raumnamen, ordne zuerst **Licht** zu und wähle anschließend **Licht-Rückmeldung**. Das funktioniert auch in beiden Fluren. Zur Auswahl stehen gelernte binäre Adressen ohne Freigabe. Bei gemeinsamer Adresse lässt du das zweite Feld frei.
3. Verbinde dich oder tippe auf **Aktualisieren**. Die App fragt bei separater Rückmeldung nur die Statusadresse für dieses Licht ab und schaltet ausschließlich über die freigegebene Schaltadresse. Eine Befehlsbestätigung ersetzt die Rückmeldung nicht. Beim Wechsel oder Lösen der Schaltadresse löst sich auch die Rückmeldung im Raum. Beide gelernten Adressen bleiben erhalten.

Die Abfrage verwendet ausschließlich gezielte `GroupValueRead`-Telegramme mit mindestens 200 ms Abstand. Sie berücksichtigt gespeicherte Zuordnungen für Licht, Ist- und Solltemperatur, gelernte Verschiebung, Heizstellwert, absolute Helligkeit und Position. Reine Fahr-, Stopp- und Schrittbefehle, unbekannte Formate und unzugeordnete Busfunde bleiben außen vor. Es gibt keinen Broadcast, keine automatische Wiederholung und keine Schreibfreigabe durch eine Leseantwort. Während des Abgleichs sind Bedienbefehle gesperrt. **Trennen** bricht ihn ab. Live-Bus und Lernmodi bleiben passiv.

## Empfangszeit der Isttemperatur ab 1.6.1

Unter **Bedienen** steht hinter dem Istwert die lokale Empfangszeit, etwa **19,6°C (Stand 10:41)**. An einem anderen Kalendertag erscheint auch das Datum. Bei wenig Platz steht die Zeit unter dem Wert. Nach mehr als 30 Minuten ohne neuen Istwert wird sie orange. Das gilt auch bei getrennter Verbindung oder nach einem Neustart. Die Farbe zeigt das Alter des letzten Empfangs an. Sie belegt keine Störung des Reglers.

Ein erneut empfangener identischer Istwert aktualisiert die Zeit. Änderungen am Sollwert oder Stellwert haben darauf keinen Einfluss. Neben dem Statusabruf beim Verbinden und Aktualisieren hört die App über die Steuerverbindung oder eine laufende Lesesitzung mit. Ohne gültigen Istwert entfällt der Zeitstempel.

## Raumregler erkennen und bedienen ab 1.6

1. **Lernen → 24 h mithören** starten. Eine kurze Sitzung genügt. Die Erkennung läuft auch im Live-Bus und beim geführten Lernen. Zum Test pro Raum nur einen Wandregler betätigen. Ausgangswert notieren, drei verschiedene Sollwerte in 0,5-Grad-Schritten einstellen und zwischen den Schritten etwa eine Sekunde warten. Anschließend den Ausgangswert wiederherstellen.
2. Unter **Lernen** Basis, Absender und Adressen prüfen. Die App sucht beim selben Sender nach mindestens drei verschiedenen, zusammengehörigen Wertepaaren. Sollwert und Verschiebung müssen jeweils innerhalb von 250 ms eintreffen und dieselbe Basis ergeben. Zwischen den Paaren dürfen höchstens 90 Sekunden liegen. Ein begleitender Einbyte-Wert wird nur bei passendem Verlauf als möglicher Stellwert vorgeschlagen. Die Erkennung setzt kein Adressschema voraus. Widersprüche, andere Datenformate und wechselnde Absender können die Erkennung verhindern.
3. **Sitzung beenden → Raum zuordnen** wählen. Optional einen am Wandregler überprüften Istwert desselben Senders auswählen. Der Istwert lässt sich später ergänzen. Unbestätigte Vorschläge gelten nur für diese Aufnahme und gehen beim Neustart, Verbindungsabbruch, Leeren des Busprotokolls oder einer neuen Sitzung verloren. Bestätigte Zuordnungen bleiben lokal je Gateway gespeichert. Belegte Plätze und fremde Zuordnungen werden nicht überschrieben.
4. **Bedienen** zeigt den letzten Sollwert und, sofern zugeordnet, Istwert und Stellwert. Das Zuordnen setzt frühere Schreibfreigaben für die übernommenen Adressen zurück. Der erkannte Sollwert, Istwert und Heizstellwert sind nur Anzeigen. Prüfen, ob die Verschiebungsadresse tatsächlich einen Befehl annimmt. Eine Beobachtung allein belegt das nicht. Nur die geprüfte **Sollwertverschiebung** separat freigeben.
5. Mit **Verbinden** den Tunnel öffnen. Den Zielwert mit **−** oder **+** wählen und die Anzeige in °C und Kelvin prüfen. Erst **Senden** schreibt die gesamte Verschiebung (DPT 9.002). Bei einer erkannten Basis von 22 °C bedeuten 20 °C eine Verschiebung um −2 K. Die App begrenzt die Verschiebung auf ±3 K in 0,5-K-Schritten und die Zieltemperatur auf 16 bis 28 °C. Die Anlage kann enger begrenzte Werte vorgeben.
6. Als ersten Funktionstest einen einzelnen Schritt wählen und am Wandregler prüfen. Nach bestätigter Übertragung wartet die App bis zu drei Sekunden auf die neue Sollwertmeldung des gelernten Absenders. Sie unterscheidet einen passenden Sollwert von einer Abweichung oder fehlenden Meldung. Es gibt keine automatische Wiederholung. Eine Sollwertmeldung ist kein Nachweis der Heizwirkung. Bei abweichender Betriebsart oder Basis am Gerät prüfen, die Verschiebung unter **Lernen** entfernen und den Regler erneut anlernen.

Manuell zugeordnete absolute Sollwerte ohne Reglerprofil bleiben als eigenständige Funktion erhalten. Die Erkennung verarbeitet neue Telegramme vor Ort. Alte Exportdateien werden nicht automatisch importiert.

## Temperatur am Wandregler protokollieren ab 1.5

1. **Live-Bus** öffnen, das Gateway wählen und **Bus-Monitor starten**. Bei einer laufenden Lernsitzung genügt der Wechsel zu **Live-Bus**. Falls nur der neue Versuch in der Datei stehen soll, vorher alte Daten exportieren und das **Busprotokoll** leeren. Die Zuordnungen bleiben erhalten.
2. Nach dem Verbinden etwa zehn Sekunden warten. Den Raum und den angezeigten Ausgangswert notieren. **Marke +** antippen und direkt danach am Wandregler um einen Schritt erhöhen. Den neuen Wert notieren. Bei einer Bestätigungstaste die Änderung am Regler übernehmen.
3. Etwa 20 Sekunden warten. **Marke −** antippen und den Regler auf den Ausgangswert zurückstellen. Nochmals 20 Sekunden warten. Die Marken sind lokale Notizen und lösen keine KNX-Befehle aus.
4. **Datei exportieren → Speichern** wählen und z. B. unter **Downloads** ablegen. Alternativ **Teilen** wählen. Die Datei enthält den Stand beim Antippen von **Datei exportieren**. Auch nach **Monitor trennen** ist der Export möglich, solange der App-Prozess läuft und das Gateway gleich bleibt.

Die UTF-8-Datei `knx-bus-…txt` enthält Ortszeiten, Quell- und Gruppenadressen, Vorgänge, Nutzdaten und cEMI-Rohdaten. Auch Aktivitäten in anderen Räumen können erkennbar sein. Die Hinweise auf vorzeichenbehaftete Einbyte-Werte oder KNX-Gleitkommazahlen sind mögliche Interpretationen. Ein Regler kann z. B. einen absoluten Sollwert, eine Verschiebung oder nur eine Rückmeldung liefern. Die Aufzeichnung belegt keine Schreibfreigabe. Bei unbekannter Funktion keine Testbefehle senden.

Der Speicher umfasst die letzten 2.000 Telegramme und Marken zusammen. Verdrängte Einträge werden gezählt. Der Live-Bus zeigt die jüngsten 120 Telegramme an. App-Neustart, Gateway-Wechsel und **Leeren** verwerfen das Protokoll im Arbeitsspeicher. Die App lädt es nicht in die Cloud. Beim Teilen entsteht eine Kopie im privaten App-Cache. Beim nächsten Teilen werden Kopien älter als 24 Stunden entfernt und höchstens 16 Kopien behalten. Bereits gespeicherte oder geteilte Dateien bleiben beim Empfänger.

**Zahnrad → OTA & Cloud → Diagnose-Protokoll → Datei exportieren** erstellt separat eine gefilterte Übersicht der App-Ereignisse ohne Freitext, Anmeldedaten oder Stacktraces. Für die Auswertung einer Regleränderung ist das Busprotokoll entscheidend.

## Kompaktliste ab 1.4

Über **Zahnrad → Alle Funktionen** bleiben Dimmer, Rollläden und die vollständige Liste aller Zuordnungen erreichbar.

1. Unter **Lernen** eine beobachtete Gruppenadresse zuordnen und speichern. Für die Kompaktliste sind die Funktionstypen **Licht schalten**, **Temperatur** (Istwert) und **Solltemperatur** (absoluter Sollwert) vorgesehen. Anschließend die Lesesitzung beenden.
2. Unter **Bedienen** auf einen Raumnamen tippen und **Licht**, **Isttemperatur** oder **Solltemperatur** auswählen. Das Plus im Licht- oder Sollwertfeld öffnet die passende Auswahl direkt. Gleiche Raumnamen stehen oben. Auch anders benannte Zuordnungen lassen sich auswählen. Ein Tipp auf den Eintrag mit Name und Gruppenadresse stellt die Verknüpfung her. Bereits belegte Adressen sind gekennzeichnet.
3. Unter **Freigeben** die Schreibadresse prüfen und separat bestätigen, falls sie noch gesperrt ist. Eine bereits vorhandene Freigabe gehört zur Adresse und gilt auch in der Kompaktliste. Isttemperaturen sind ausschließlich Messwerte.
4. Über **Verbinden** den Tunnel öffnen. Bei aktuellem Zustand sendet ein Tipp auf den freigegebenen Lichtschalter direkt. Mit **−** und **+** einen Sollwert in 0,5-Grad-Schritten von 16 bis 28 °C wählen und mit **Senden** bestätigen. Das Kreuz verwirft den Entwurf. Die Anzeige zeigt den letzten Buswert. Ein Stern markiert den zuletzt bestätigten Befehl, bis eine neue Beobachtung über diese Adresse eintrifft oder die Verbindung endet. Die tatsächliche Wirkung am Gerät kann abweichen.

**Ändern** verknüpft eine andere gelernte Adresse. **Lösen** entfernt nur den Platz in der Kompaktliste. Die gelernte Funktion und ihre Schreibfreigabe bleiben unter **Alle Funktionen** bestehen. Zum Sperren einer Adresse **Freigabe ändern → Freigabe widerrufen** wählen. Änderungen an der ursprünglichen Zuordnung unter **Lernen** lösen die betroffene Verknüpfung und widerrufen die Freigabe. Die Liste wird lokal je Gateway gespeichert. Alte Daten werden ohne automatische Raumbelegung übernommen.

## Alle Funktionen ab 1.3

1. Unter **Lernen** eine Gruppenadresse beobachten und mit Raum, Name und Funktion speichern. Befehlsadressen durch gezieltes Betätigen des Wandtasters prüfen. Eine Rückmeldung des Aktors kann ebenfalls wie ein Schreibtelegramm aussehen. Die App kann diese Rollen ohne Projektdatei nicht sicher unterscheiden.
2. Die Lesesitzung beenden und **Bedienen** öffnen. Bereits gespeicherte Zuordnungen aus 1.2 bleiben erhalten und starten gesperrt. Die Raumfilter unter **Zahnrad → Alle Funktionen** zeigen zusammengehörige Bedienfelder. Für Fahrt, Stopp und Position denselben Raum und Namen mit jeweils einer eigenen Adresse verwenden.
3. **Freigeben** öffnet die Prüfung von Adresse, Gateway und Datenpunkttyp. Nur geprüfte Befehlsadressen freigeben. Unbekannte Typen, widersprüchliche Datenlängen, Messwerte und Adressen ohne beobachtetes Schreibtelegramm bleiben gesperrt. Die Freigabe lässt sich widerrufen. Änderungen der Zuordnung, Entfernen oder Löschen der zugehörigen Beobachtung heben sie auf.
4. Über **Verbinden** den lokalen Tunnel öffnen. Erst die Bedienknöpfe lösen echte Gruppenbefehle aus. Bei Schiebereglern und Sollwerten erst den Wert wählen, dann **Senden** drücken. Beim Verbinden werden nur Leseanfragen gesendet. Das Öffnen eines Raums und Freigeben senden keine Gruppenwerte.

| Funktion | Format und Bedienung |
| --- | --- |
| Licht | DPT 1.001, Ein oder Aus |
| Dimmen | DPT 3.007, Schritte von 12,5 % und Stopp, oder DPT 5.001, absolute Helligkeit von 0 bis 100 % |
| Rollladen | DPT 1.008, Auf und Ab. DPT 1.007, separate Stopp- bzw. Schrittadresse. DPT 5.001 für die absolute Position |
| Temperatur | Istwerte nur zur Anzeige. Absolute Solltemperatur über DPT 9.001 von 16 bis 28 °C in Schritten von 0,5 °C. Für erkannte Regler ab 1.6 alternativ DPT 9.002 über die Verschiebungsadresse |

Die Bedienung braucht einen klassischen KNXnet/IP-Tunnel im selben privaten WLAN- oder LAN-Subnetz. Die App prüft die gespeicherten Hardwarekennungen anhand einer neuen Gerätebeschreibung. Das ersetzt keine Authentifizierung. Nur im eigenen vertrauenswürdigen Heimnetz verwenden. Für KNX IP Secure und reine Routing-Schnittstellen gibt es keine Schreibfunktion.

Bei App-Wechsel, Displaysperre, Verlassen der Bedienung oder nach 30 Minuten endet die Steuerverbindung. Der unabhängige Lesedienst kann weiterhin im Hintergrund laufen, wenn der Lesemodus gewählt ist. Die App sendet keine Befehle automatisch erneut. Eine positive Übertragungsbestätigung belegt keinen mechanischen Endzustand. Die angezeigten Werte stammen vom Bus, der Zeitstempel gibt die letzte Beobachtung an. Bei unklarer Übertragung zuerst die tatsächliche Wirkung prüfen. Bei Rollläden den Wandtaster zum Anhalten erreichbar halten. Ein Stoppbefehl kann im Stillstand einen kurzen Schritt auslösen.

## Lernen und Hintergrundbetrieb ab 1.2

In **Lernen** eine Schnittstelle wählen. Die App verbindet sich nach einem bewussten Start per KNXnet/IP-Tunnel oder lauscht auf Routing-Telegramme des gewählten Gateways. Der Live-Bus teilt die Sitzung. Lernen und Live-Bus senden keine Gruppenwerte. Für den Tunnel sind Verbindungsverwaltung, Bestätigungen und Lebenszeichen erforderlich.

- **24 h mithören** sammelt pro Gateway die bis zu 512 zuletzt aktiven Gruppenadressen aus Schreib- und Antworttelegrammen. Die App zeigt letzte Werte, Quelle, Häufigkeit und Änderungen. Wiederholte Sitzungen ergänzen die Beobachtungen. Eine Adresse unter „Zuordnen“ mit Raum, Name und Funktion versehen.
- **Geführt lernen** verbindet den Bus für 10 Minuten. Unter „Taster vorbereiten“ z. B. Wohnzimmer, Deckenlicht und Licht schalten eintragen. Mit „30 s starten“ die Messung beginnen und nur den gewählten Taster betätigen. Nach Ablauf oder „Jetzt auswerten“ die vorgeschlagenen Adressen prüfen. Gezielte Messungen funktionieren auch während des passiven Lernens. Änderungen und Schreibtelegramme erhöhen den Rang. Der Rang ist keine Wahrscheinlichkeit.
- Ein oder aus, Fahrt und Stopp können gleich aussehen. Eine Temperatur kann Ist- oder Sollwert sein. Schaltbefehl und Rückmeldung können zu verschiedenen Adressen gehören. Bei Unsicherheit einzeln wiederholen. Die Funktion bleibt eine Vermutung, bis sie manuell bestätigt wird. Stille Teilnehmer sind auf diesem Weg unsichtbar.
- Die Zuordnungen und Zusammenfassungen werden lokal im privaten, von System-Backups ausgenommenen Speicher des Geräts gesichert. Änderungen an Zuordnungen werden sofort zum Speichern übergeben, Beobachtungen etwa alle 10 Sekunden und beim Beenden. Rohtelegramme bleiben bis zum manuellen Export im Arbeitsspeicher. Das Löschen der Beobachtungen lässt Zuordnungen bestehen.

**Hintergrundaufnahme.** Den Start bei geöffneter App auslösen und Benachrichtigungen zulassen, damit die Stopp-Aktion sichtbar ist. Die Sitzung läuft in einem Vordergrunddienst für verbundene Geräte weiter, auch beim Wechsel der App und bei ausgeschaltetem Display. „Beenden“ in der Benachrichtigung oder „Sitzung beenden“ in der App gibt die Verbindung frei. Der Live-Bus ist ebenfalls auf 24 Stunden begrenzt. Der Dienst versucht nach Verbindungsverlust eine Wiederverbindung mit wachsendem Abstand. Eine unterbrochene geführte Messung bitte wiederholen.

Für lange Aufnahmen das Telefon im Heim-WLAN lassen und am besten laden. Der Dienst hält die CPU während der Sitzung wach. Androids Tiefschlaf, Energiesparregeln, ein Netzwechsel oder ein Prozessabbruch können Lücken verursachen. Akku-Einstellungen bei Bedarf prüfen. Nach erzwungenem Stopp oder Neustart des Telefons manuell neu starten.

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

Unter **Zahnrad → OTA & Cloud → Diagnose-Protokoll** stehen das gewählte Interface, das Subnetz und die Scanstatistik. Fehler enthalten den betroffenen Schritt und nach Möglichkeit die Fehlerklasse. Das Protokoll enthält lokale Netzwerkdaten. Vor dem Teilen prüfen.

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

Der Workflow **Android checks** erstellt ausschließlich für den Build auf dem Runner eine Firebase-Platzhalterdatei. Er führt JVM-Tests aus, kompiliert die Debug-App und prüft auf einem isolierten Android-15-Emulator den echten Dienst mit synthetischer Telegrammquelle bei App-Wechsel und ausgeschaltetem Display. Die Bedienoberfläche und der Steuerkanal werden mit simulierten Zuständen und einem lokalen Testpartner ohne Netzwerk geprüft. Er veröffentlicht keine APK, verwendet keine privaten Signaturschlüssel und verändert den Branch `ota` nicht.

### Prüfung mit echter Hardware

- Ein normal erreichbares Gerät sollte als ein Gateway erscheinen, auch wenn mehrere Antworten eintreffen.
- Bei einer abweichenden statischen IP die angezeigte Adresse, den Gruppenempfang und den Hinweis zum Subnetz kontrollieren.
- Bei ausgebliebenen Antworten zuerst die Diagnosezähler und die LAN-Verbindung überprüfen. Eine gespeicherte Anlage muss als unbestätigt gekennzeichnet bleiben.
- Die Suche abbrechen und neu starten. Auch nach dem Neustart muss der Beitritt zur Multicastgruppe möglich sein.

Weitere Informationen bieten die [Merten-Applikationsbeschreibung](https://www.merten.de/fileadmin/import/files/merten/knx_applikationsbeschreibung/MEG6500-0113_SW_2013_14_DE.pdf) und die [InSideControl-Produktseite](https://www.merten.de/produkt/mtn6500-0113-insidecontrol-gateway.html).

## Signiertes OTA-Update

Für die Veröffentlichung auf dem bestehenden Branch `ota` verwendet GitHub Actions die Repository-Secrets `ANDROID_KEYSTORE_BASE64` (bisherige `keystore/cekay-dev.jks`) und `GOOGLE_SERVICES_JSON_BASE64` (passende `app/google-services.json`). Beide Dateien jeweils als Base64 kodieren. Abweichende Signiereinstellungen können als `CEKAY_KEYSTORE_PASSWORD`, `CEKAY_KEY_ALIAS` und `CEKAY_KEY_PASSWORD` hinterlegt werden. Private Dateien und Passwörter gehören ausschließlich in die lokale Buildumgebung oder die Actions-Secrets.

Für ein Update `versionCode` erhöhen, `versionName` und `ota-notes.txt` aktualisieren. **Publish signed OTA** auf `main` manuell starten oder beim Push der Gradle-Änderung auf `main` das Kennzeichen `[ota]` in die Commit-Nachricht aufnehmen. Nach erfolgreichen Tests und Release-Build prüft der Publisher mit Android Build Tools die Paket-ID, die Version und das Signaturzertifikat beider APKs. APK und Manifest erscheinen gemeinsam in einem Folgecommit auf `ota`. Bei fehlenden Secrets oder abweichender Signatur bleibt der Kanal unverändert.
