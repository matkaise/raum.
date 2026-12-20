# raum. – Sicherheitsprüfung (M7)

Stand: 22.09.2026 · App 0.7.0 · DB-Schema v2 · Prüfung gegen Spezifikation Kapitel 11 und 12.4.

## Ergebnisübersicht

| Bereich | Anforderung | Umsetzung | Status |
|---|---|---|---|
| Local-first | 11.1, 12.4 | Keine Telemetrie, kein eigenes Konto; Ortssuche über eingebaute Liste statt Ortungsdienst. Internetverbindungen nur freiwillig und ab Werk aus: Wetter, Home Connect, Grohe Blue, MOVA, Kalender und Sonos-Cover aus dem Internet (siehe unten). Sonos selbst läuft lokal | ⚠️ Abweichung (opt-in) |
| Teilen (Multi-Admin) | – | Kopplungsfenster nur auf Nutzeraktion, PIN-geschützt, 15 min gültig, wird beim Schließen des Dialogs widerrufen; neue Admins und Entzug im Protokoll; „Übergabe vorbereiten“ entfernt alle fremden Admins vor dem Auflösen der eigenen Fabric – je Gerät frisch gelesen und durch erneutes Lesen bestätigt; nicht bestätigte Geräte werden angezeigt, die eigenen Schlüssel nur nach ausdrücklicher Wahl („Unvollständig abschließen“) gelöscht | ✅ |
| Bridge | – | Einschalten und Koppeln PIN-geschützt; Kopplungsfenster nur auf Nutzeraktion (15 min); Befehle nur für freigegebene Geräte und nur von gekoppelten Apps, jeweils mit Quelle im Protokoll; über denselben Weg wie Bedienung am Panel (Offline-Schutz). Werksreset und Übergabe löschen alle Bridge-Kopplungen – durch Beenden des Bridge-Prozesses und direktes Löschen seines Speichers, auch bei ausgeschalteter Bridge; sonst bricht der Reset ab. Die echte Bridge ist ein Matter-Server im LAN (mDNS, UDP/TCP 5540) im eigenen Prozess `:bridge` – nur bei eingeschalteter Bridge; Zugriff nur für per Kopplung aufgenommene Apps (CASE, ACL je Fabric). Kopplungsfenster mit einmaligem Code je Öffnung, nur mDNS (kein BLE), nicht beim Start. Bridge-Identität (Fabrics anderer Apps, Betriebsschlüssel) in eigenem AES-GCM/Keystore-Speicher (`raum_bridge_kvs`). Echtheitsnachweis: DAC-Schlüssel wird im Android-Keystore des Panels erzeugt (StrongBox, wenn vorhanden; nur CSR verlässt das Gerät) oder – alternativ – mit Schlüssel importiert; Kette, IDs und Schlüsselzugehörigkeit geprüft, Signatur im Keystore; ohne eigenes: Test-DAC des SDK (0xFFF1/0x8000). Siehe docs/VENDOR.md | ✅ / ⚠️ Test-DAC bis zur Zertifizierung |
| KI-Assistenten (MCP) | – | Ab Werk aus; Einschalten, Koppeln, „Neu verbinden“ und „Darf Szenen ausführen“ PIN-geschützt (falls PIN gesetzt). Kleiner HTTP-Server im Heimnetz (Port 8790), läuft nur bei eingeschalteter Funktion **und** gekoppeltem Assistenten oder offenem Kopplungsfenster. Nur Absender mit privater/Loopback/Link-local/ULA-Adresse; `Host` muss IP, `localhost` oder `.local` sein und ein mitgeschickter `Origin` genau dazu passen (Schutz gegen DNS-Rebinding); höchstens 4 Verbindungen, Kopf ≤ 8 KB, Rumpf ≤ 256 KB, 10 s Lese-Timeout, 240 Anfragen/min je Absender, nach 10 falschen Schlüsseln 10 min Sperre. Kopplung: Fenster nur auf Tippen am Panel (10 min), 6-stelliger Code im Browser und am Panel, Bestätigung am Panel; die Anfrage-ID (128 bit) kennt nur der anfragende Browser; der Schlüssel (256 bit) wird genau einmal an diese Seite ausgegeben und nur als SHA-256 gespeichert (eigene Datei `raum_agents`), Vergleich in konstanter Zeit. Kein automatischer Ablauf (Entscheidung Nutzer 16.11.2026) – Zugriff endet mit „Trennen“, „Neu verbinden“ (alter Schlüssel sofort ungültig), Werksreset oder Übergabe. **Agenten machen nur Vorschläge** (eigene Tabelle `agent_proposals`): Szenen, Abläufe und Löschungen werden geprüft (Geräte vorhanden, Zielzustand und Wertebereich passen zum Gerät) und erst nach Bestätigung am Panel über denselben Weg wie die Editoren gespeichert, mit Quelle im Protokoll; Warnungen bei möglicher Schleife, Heizung aus/Moduswechsel, Rollläden nachts, Änderung einer von aktiven Abläufen benutzten Szene, Löschen; zwischenzeitlich geänderte Originale werden nur nach ausdrücklicher Bestätigung überschrieben. Es gibt keine Werkzeuge für Einstellungen, PIN, Sicherung, Matter, Bridge oder Zugangsdaten. Optional je Assistent „Darf Szenen ausführen“ (ab Werk aus). Bekannte Grenze: HTTP ohne Verschlüsselung im WLAN (Zertifikat für Heimnetz-Adressen nur mit Browserwarnung; OAuth lehnen MCP-Clients ohne HTTPS ab) – wer im WLAN mitliest, kann den Schlüssel sehen, damit aber nur Vorschläge anlegen und lesen. Werksreset und Übergabe löschen Assistenten und Vorschläge und schalten die Funktion aus; beides gehört nicht in die Sicherung | ✅ / ⚠️ Klartext im WLAN |
| Lokale Schnittstelle (Home Assistant & Co.) | – | Ab Werk aus; Einschalten, Koppeln und „Neu verbinden“ PIN-geschützt (falls PIN gesetzt). Eigener HTTP-Server im Heimnetz (Port 8791) mit denselben Schutzmaßnahmen wie bei den KI-Assistenten (nur Heimnetz-Absender, Host/Origin-Prüfung gegen DNS-Rebinding, Größen-, Zeit- und Verbindungsgrenzen, 240 Anfragen/min, Sperre nach falschen Schlüsseln) und derselben Kopplung (Fenster 10 min, 6-stelliger Code, Bestätigung am Panel, Schlüssel 256 bit einmal ausgegeben, nur als SHA-256 in eigener Datei `raum_panel_api`). Läuft nur bei eingeschalteter Funktion **und** verbundenem System oder offenem Kopplungsfenster. Kann **nur** das Display schalten (an/aus/Bildschirmschoner, jeder Wechsel mit Quelle im Protokoll) und Displayzustand, Displayhelligkeit, Umgebungslicht (Rohwert) und Anwesenheit (Näherungssensor) lesen – keine Geräte, Szenen, Einstellungen oder Zugangsdaten. Kein CORS: Webseiten im Browser können den Schlüssel-Kopf nicht mitschicken. raum. baut selbst keine Verbindung zu Home Assistant auf. Bekannte Grenze wie oben: HTTP ohne Verschlüsselung im WLAN – wer mitliest, kann den Schlüssel sehen und damit das Display schalten und die Anwesenheit lesen. Werksreset und Übergabe löschen die Verbindungen und schalten die Funktion aus; nicht in der Sicherung | ✅ / ⚠️ Klartext im WLAN |
| Internet-Berechtigung | 11.1 | `INTERNET` nur für das Wetter (HTTPS zu api.met.no), Home Connect (HTTPS zu api.home-connect.com), Grohe Blue (HTTPS zu idp2-apigw.cloud.grohe.com), MOVA (HTTPS zu `<region>.iot.mova-tech.com:13267`), Kalender (HTTPS zu caldav.icloud.com bzw. dem Rechner des eingefügten Links), freiwillige Sonos-Cover (HTTPS zu den Bildservern der Musikdienste) und Matter über IP; eingehend nur die lokalen Seiten/Server im Heimnetz (MOVA- und Kalender-Anmeldung, KI-Assistenten, lokale Schnittstelle); `usesCleartextTraffic=false` | ✅ |
| WLAN-Verwaltung | 11.1 | Verbinden/Schalten nur als Device Owner. Berechtigungen: `ACCESS/CHANGE_WIFI_STATE`, `NEARBY_WIFI_DEVICES` (`neverForLocation`), `ACCESS_FINE/COARSE_LOCATION` – Letztere nur, weil Android Netznamen und Suchergebnisse sonst verbirgt; raum. fragt nie einen Standort ab. Als Device Owner erteilt raum. sich diese Berechtigungen selbst. WLAN-Passwörter speichert Android, nicht raum. | ✅ |
| Klartextverkehr | 11.1 | `usesCleartextTraffic="false"`. Einzige Ausnahme: das Dataset eines OpenThread Border Routers per HTTP (REST-API, Port 8081 – dort nur HTTP), über einen eigenen Minimal-Client, der **nur private/Link-lokale Adressen** (10/8, 172.16/12, 192.168/16, fe80::/10, fc00::/7) zulässt und nur auf ausdrückliche Nutzeraktion. Ansonsten fragt raum. dort nur `/node/state` ab (Erkennung). Zweite Ausnahme: Sonos-Lautsprecher (UPnP/SOAP, Port 1400 – nur HTTP) über einen eigenen Minimal-Client mit derselben Beschränkung auf private/Link-lokale Adressen; Cover über den Lautsprecher (`/getaa`) ebenso | ✅ (begrenzte Ausnahmen) |
| Thread-Dataset und WLAN für Commissioning | 11.2, 10.3 | AES-256-GCM mit Schlüssel im Android Keystore (`raum_secrets_v1`, hardwaregestützt, sofern vorhanden); Schlüsselname als AAD. Auf dem Datenträger nur IV + Chiffrat; Netzname nur zur Anzeige aus dem entschlüsselten Dataset. Nie im Protokoll, nie angezeigt (nur Netzname, Kanal, PAN-IDs). Ändern PIN-geschützt; Werksreset und Übergabe löschen beides. Gerätetest prüft, dass kein Klartext gespeichert wird | ✅ |
| Bluetooth | 11.1 | `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_CONNECT`; bis Android 11 `BLUETOOTH`/`BLUETOOTH_ADMIN` + Standort (von Android für BLE-Suche verlangt). Suche nur während einer Kopplung (Matter-Dienst 0xFFF6, gefiltert nach Diskriminator) | ✅ |
| Android-Backup | 12.4 | `allowBackup=false`, `fullBackupContent=false`, `dataExtractionRules` schließen Cloud- und Gerät-zu-Gerät-Übertragung aus | ✅ |
| Google Play Services | 11.1 | Keine Abhängigkeit; läuft auf AOSP-Images | ✅ |
| Administrator-PIN | 11.2, 11.3 | PBKDF2-HMAC-SHA256, 120 000 Iterationen, 16-Byte-Salt; Vergleich in konstanter Zeit; Sperre nach 5 Fehlversuchen mit Verdopplung bis 15 min, übersteht Neustarts | ✅ |
| Wartungsmodus | 11.3, SYS-006 | Mit PIN: nur nach PIN. Ohne PIN: offen, mit dauerhaftem Warnhinweis (bewusste Abweichung, siehe unten). Automatische Sperre nach 5 min ohne Bedienung; kritische Aktionen mit zweiter Bestätigung | ⚠️ Abweichung |
| Kiosk | 11.3 | Device Owner, Lock Task, kein Keyguard, keine Statusleiste; nur raum. und der System-Dateidialog sind freigegeben | ✅ |
| Sicherungen | BAK-002 | AES-256-GCM, Schlüssel aus Passwort (PBKDF2, 310 000 Iterationen), Kopf authentisiert; ohne PIN und ohne Fabric-Schlüssel | ✅ |
| Werksreset | RST-001/002/003 | Fabric auflösen, Tabellen leeren, `secure_delete=ON`, WAL-Checkpoint + `VACUUM`, Einstellungen und PIN löschen. Bestätigung mit PIN – ohne PIN mit ausdrücklicher zweiter Bestätigung | ✅ / ⚠️ ohne PIN |
| Logs | LOG-003 | Protokoll enthält keine PIN, Passwörter oder Schlüssel; Diagnoseexport nur auf Nutzeraktion | ✅ |
| Updates | 11.4 | Nur gleicher Paketname, identisches Signaturzertifikat (SHA-256), höhere Version; Sicherungspunkt vor Installation | ✅ |
| Release-Build | 11.4 | R8-Minifizierung + Ressourcen-Shrinking; Signatur aus `keystore.properties` (nicht eingecheckt) | ✅ |
| ADB im Endkundenbetrieb | 11.1 | Schaltbar im Wartungsmodus (Device Owner). **Muss vor Auslieferung deaktiviert werden.** | ⚠️ Betriebsschritt |
| Matter-Credentials | 11.2 | Root-CA-Schlüssel, Betriebsschlüssel, Zertifikate und Sitzungsschlüssel des Matter-SDK liegen in `EncryptedKeyValueStore`: jeder Eintrag einzeln AES-256-GCM, Schlüssel nicht exportierbar im Android Keystore (`raum_matter_kvs_v1`, TEE/StrongBox, sofern vorhanden – Anzeige unter Einstellungen → Matter und Thread), Eintragsname als AAD. Bestehende Installationen werden beim Start übernommen (zurückgelesen und verglichen, erst dann Klartext gelöscht; abgebrochene Übernahme wird wiederholt, ohne neuere Werte zu überschreiben). Ist der Keystore nicht nutzbar, bleibt es beim bisherigen Speicher (Anzeige „unverschlüsselt“) – die Fabric geht nie verloren. Werksreset löscht alles. **Grenze:** Das SDK rechnet mit den Schlüsseln im Arbeitsspeicher; Signieren direkt im Keystore bräuchte einen eigenen Operational-Credentials-Issuer und eine neue Fabric (alle Geräte neu koppeln) – bewusst nicht umgesetzt | ✅ (verschlüsselt, Signatur im Prozess) |
| Echtheitsprüfung (Attestation) | 10.x | PAA-Stammzertifikate lokal (kein DCL-Abruf); Geräte ohne passende PAA nur nach ausdrücklicher Bestätigung, mit Protokolleintrag | ✅ |
| Matter im LAN | 11.1 | Im Modus „Echte Geräte“ lauscht raum. als Controller (UDP 5540, mDNS `_matter._tcp`). Test-Hersteller-ID 0xFFF1 | ⚠️ vor Auslieferung eigene VID |

## Android Lint

`./gradlew :app:lintDebug`: **0 Fehler**. Behoben wurden u. a. zwei API-Level-Fehler (Aufrufe ab API 31/33 ohne
Absicherung – hätten auf Android-11-Panels, z. B. dem T10 Pro mit aktueller Firmware, zum Absturz geführt) und
Activity-Casts aus `LocalContext`.

Bewusst beibehalten (mit Begründung im Code):

- `WakelockTimeout` – dauerhafter partieller WakeLock im Kerndienst; das Panel hängt am Netzteil, Automationen und
  Sensoren müssen bei ausgeschaltetem Display laufen.
- `ApplySharedPref` – `commit()` für PIN-Fehlversuche und Reset, weil unmittelbar danach ein Neustart folgen kann.
- `DiscouragedApi` (feste Querformat-Ausrichtung) – Wandpanel ist fest montiert; das Layout funktioniert trotzdem
  bei anderen Größen.

## Exportierte Komponenten

| Komponente | Grund | Schutz |
|---|---|---|
| `MainActivity` | Launcher/HOME | – (Startbildschirm) |
| `BootReceiver` | `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED` | Beide Broadcasts sind systemgeschützt; Receiver startet nur den eigenen Dienst |
| `RaumDeviceAdminReceiver` | Device Admin | `BIND_DEVICE_ADMIN` |
| `CoreService`, `UpdateStatusReceiver` | – | nicht exportiert |

## Bewusste Abweichung: Wetter aus dem Internet (11.1)

Auf Wunsch des Auftraggebers (23.09.2026) kann raum. die Wettervorhersage von **MET Norway** (Norwegisches
Meteorologisches Institut, api.met.no, CC BY 4.0) anzeigen. Das ist die einzige Verbindung ins Internet.

| Punkt | Umsetzung |
|---|---|
| Einwilligung | Ab Werk **aus**; Schalter in Einstellungen → Wetter und in der Einrichtung, mit Erklärung, was gesendet wird |
| Übertragene Daten | Standort auf 2 Nachkommastellen gerundet (~1 km) und User-Agent `raum-panel/<Version>` (+ Betreiberkontakt, siehe unten). Kein Konto, keine Geräte- oder Nutzerkennung, keine Gerätedaten |
| Häufigkeit | Frühestens alle 30 min, sonst nach `Expires` (höchstens 2 h); bedingte Abfrage (`If-Modified-Since`); bei Fehlern 1–60 min Rückoff, bei 429 deutlich länger. „Jetzt aktualisieren“ höchstens alle 10 min |
| Ausfall | Kern (Steuerung, Szenen, Automationen) hängt nicht davon ab; ohne Netz zeigt die Übersicht den letzten Stand („Stand 13:00“, bis 48 h) oder nur den Himmel |
| Datenhaltung | Letzte Antwort in `files/weather.json`; gelöscht beim Abschalten, bei „Übergabe vorbereiten“ und beim Werksreset. Nicht in Diagnosepaket oder Übergabeprotokoll |
| Transport | Nur HTTPS, Zertifikatsprüfung durch Android; keine eigene Vertrauenskette |

**Nutzungsbedingungen MET Norway:** Anfragen müssen eine eindeutige Kennung mit Kontakt tragen. Vor Auslieferung
in `gradle.properties` setzen: `raumWeatherContact=mailto:betrieb@example.com` (oder eine Website). Fehlt der
Kontakt, kann MET Anfragen mit 403 ablehnen – raum. zeigt dann „vom Dienst abgelehnt“.

Lokale Alternative ohne Internet: einen Matter-Temperatursensor als Außensensor wählen (Einstellungen → Wetter).

## Bewusste Abweichung: Home Connect über die Cloud (11.1)

Auf Wunsch des Auftraggebers (10.11.2026) bindet raum. Bosch-/Siemens-/Neff-/Gaggenau-Hausgeräte über die offizielle
**Home Connect API** der BSH Hausgeräte GmbH ein (Seite „Haushalt“). Diese Geräte sprechen kein Matter; die einzige
offizielle Schnittstelle ist die Cloud. Vorbild für Abläufe und Grenzen: das Indigo-Plugin
simons-plugins/indigo-home-connect.

| Punkt | Umsetzung |
|---|---|
| Einwilligung | Ab Werk **aus**. Einstellungen → Home Connect: „Aus“, „Demo“ (simuliert, ohne Netz) oder „Eigene Geräte“, mit Erklärung, was übertragen wird. Seite und Übersichtsreihe erscheinen nur, wenn eingeschaltet |
| Anmeldung | OAuth 2.0 **Device Flow**: raum. zeigt Code + QR-Code, bestätigt wird auf dem Telefon mit der SingleKey ID – das Passwort wird nie am Panel eingegeben. Client-ID einer eigenen Anwendung (developer.home-connect.com) – fest eingebaut über die Build-Eigenschaft `raumHomeConnectClientId` oder am Panel eingetragen; optional Client Secret (eingebautes liegt im APK, ein am Panel eingetragenes verschlüsselt im Keystore). Scopes: `IdentifyAppliance Monitor Settings Control` |
| Zugangsdaten | Access-/Refresh-Token und Client Secret AES-256-GCM-verschlüsselt im Keystore (`raum_secrets_v1`, Einträge `homeconnect_*`); Refresh-Token wechselt bei jeder Erneuerung, Erneuerungen serialisiert. Widerrufene Anmeldung → Hinweis „neu anmelden“. Client-ID und Programm-Zwischenspeicher (nicht geheim) in `raum_homeconnect` |
| Übertragene Daten | Befehle (Programm starten/stoppen/pausieren, Ein/Aus) und Abfragen zu Gerätezustand und Programmen des eigenen Home-Connect-Kontos; `Accept-Language` für Programmnamen. Keine Daten anderer Geräte, kein Standort |
| Häufigkeit | Ein einziger Ereignisstrom (SSE) für alle Geräte statt Abfragen; nach (Wieder-)Verbinden Status neu lesen; Programmlisten 24 h zwischengespeichert, Programmdetails einmalig. Tageszähler (BSH: 1000/Tag) – Abfragen ab 900, Befehle ab 990 gesperrt; `Retry-After` bei 429; Wiederverbinden mit Rückoff bis 15 min. Befehle werden vorher lokal geprüft (Fernstart erlaubt, nicht am Gerät bedient, bereit), damit keine absehbar abgelehnten Anfragen das Kontingent oder die BSH-Sperre (10 Fehler/10 min) auslösen |
| Fernstart | Nur möglich, solange „Fernstart“ am Gerät erlaubt ist (BSH-Regel, verfällt nach ~24 h); raum. kann das nicht umgehen und zeigt den Hinweis |
| Ausfall | Kern (Matter, Szenen, Automationen) hängt nicht davon ab; Seite zeigt „Verbindung unterbrochen – neuer Versuch um …“ |
| Datenhaltung | „Abmelden“ löscht die Tokens; „Übergabe vorbereiten“ und Werksreset löschen Tokens, Client Secret, Einstellungen und Zwischenspeicher |
| Transport | Nur HTTPS, Zertifikatsprüfung durch Android |

## Bewusste Abweichung: Grohe Blue über die Grohe-Cloud (11.1)

Auf Wunsch des Auftraggebers (11.11.2026) kann raum. einen Grohe Blue (Wasser still/medium/sprudelnd) auf der Seite
„Haushalt“ bedienen. Grohe bietet dafür **keine offizielle Schnittstelle**; raum. nutzt die Grohe-Cloud „ONDUS“, die
auch die Grohe-App verwendet (Vorbild: lennartkaden/Grohe-Blue-API-Python, koproductions-code/groheblue). Sie kann sich
ohne Ankündigung ändern.

| Punkt | Umsetzung |
|---|---|
| Einwilligung | Ab Werk **aus**. Einstellungen → Grohe Blue: „Aus“, „Demo“ (simuliert, ohne Netz) oder „Eigenes Gerät“, mit Hinweis auf die inoffizielle Schnittstelle |
| Anmeldung | Grohes eigene Login-Seite in einem WebView im Panel. raum. liest Eingaben nicht mit und speichert kein Passwort; abgefangen wird nur die Weiterleitung `ondus://…`, die gegen Tokens eingelöst wird. Vor jeder Anmeldung werden WebView-Cookies gelöscht |
| Zugangsdaten | Access-/Refresh-Token AES-256-GCM-verschlüsselt im Keystore (`raum_secrets_v1`, Eintrag `grohe_tokens`); abgelaufene Anmeldung → „neu anmelden“ |
| Übertragene Daten | Abfrage `GET /v3/iot/dashboard` (Geräte, Filter-/CO₂-Stand) alle 10 min und nach dem Zapfen; Zapfbefehl (Wasserart, Menge 50–2000 ml) nur auf Knopfdruck |
| Datenhaltung | „Abmelden“ löscht die Tokens; „Übergabe vorbereiten“ und Werksreset löschen Tokens und Einstellungen |
| Transport | Nur HTTPS, Zertifikatsprüfung durch Android |

## Bewusste Abweichung: MOVA-Roboter über die MOVA-Cloud (11.1)

Auf Wunsch des Auftraggebers (13.11.2026) zeigt und steuert raum. MOVA-Saug- und Mähroboter (Seite „Haushalt“, Reihe
auf der Übersicht). MOVA bietet **keine offizielle Schnittstelle** und kein Matter; raum. nutzt die Cloud der
MOVAhome-App (Dreame-Plattform, Mandant MOVA). Protokoll nach Tasshack/dreame-vacuum und antondaubert/dreame-mower (MIT).
Sie kann sich ohne Ankündigung ändern.

| Punkt | Umsetzung |
|---|---|
| Einwilligung | Ab Werk **aus**. Einstellungen → MOVA: „Aus“/„An“, mit Hinweis auf die inoffizielle Schnittstelle |
| Anmeldung | MOVA hat keine Login-Seite: E-Mail und Passwort werden im Panel eingegeben und einmal an MOVA geschickt (Passwort als MD5 mit dem Salz der App, wie die App selbst). Das Passwort wird nicht gespeichert, das Feld danach geleert |
| Anmeldung per Handy (QR) | Standardweg. Das Panel bietet höchstens 5 Minuten lang eine Seite im Heimnetz an (Port 8765, sonst zufällig; nur private/Loopback/ULA-Adressen, nur ein zufälliger Einmal-Pfad, höchstens 5 Versuche; CSP ohne fremde Quellen, `no-store`, `no-referrer`). Der QR-Code trägt hinter `#` einen 256-bit-Schlüssel, der nie übers Netz geht und von der Seite sofort aus Adresszeile/Verlauf entfernt wird. Die Seite verschlüsselt E-Mail/Passwort/Region im Browser (SHA-256 im Zählerbetrieb mit Nonce pro Versuch, HMAC-SHA-256; WebCrypto steht ohne HTTPS nicht zur Verfügung), das Panel prüft die HMAC und lehnt wiederholte Nonces ab. HTTP statt HTTPS, weil ein Zertifikat für eine Heimnetz-Adresse nur mit Browserwarnung ginge. Der Server endet nach Erfolg (15 s später), Ablauf oder Verlassen der Seite |
| Zugangsdaten | Nur Refresh-Token, Region, Mandant und Kontoname AES-256-GCM-verschlüsselt im Keystore (`raum_secrets_v1`, Eintrag `mova_session`); Access-Token nur im Speicher. Abgelaufene Anmeldung → „neu anmelden“ |
| Übertragene Daten | Geräteliste alle 30 min; Zustand (Zustand, Fehler, Akku, Laden, Fläche, Dauer, Saugstärke, Reinigungsart) alle 20 s, solange ein Roboter arbeitet, sonst alle 5 min; Befehle (Start, Pause, Station, Beenden, Saugstärke, Reinigungsart, Räume/Zonen) nur auf Knopfdruck. Karten: Sauger fordert das Kartenbild an (Aktion 6:1) und lädt es über eine kurzlebige Download-Adresse der MOVA-Cloud (entschlüsselt mit Schlüssel aus dem Dateinamen und Modell-IV); Mäher liest die Kartenkopie aus den Gerätedaten (`iotuserdata/getDeviceData`) und Position/Station über 2:50 – jeweils jede Minute während der Fahrt, sonst alle 15 min. Karten bleiben im Speicher; nur der Debug-Build legt Rohdaten in `files/mova_debug/` ab |
| Datenhaltung | „Abmelden“ löscht die Sitzung; „Übergabe vorbereiten“ und Werksreset löschen Sitzung und Einstellungen |
| Transport | Nur HTTPS, Zertifikatsprüfung durch Android; kein Nachbilden von App-Fingerabdrücken |

## Bewusste Abweichung: Kalender aus iCloud und Google (11.1)

Auf Wunsch des Auftraggebers (19.11.2026) zeigt raum. Termine (Seite „Kalender“, Tagesband auf der Übersicht) – **nur
lesen**, Ändern bleibt in iCloud bzw. Google.

| Punkt | Umsetzung |
|---|---|
| Einwilligung | Ab Werk **aus**: ohne verbundene Quelle keine Anfrage, keine Seite, kein Band |
| iCloud | CalDAV (RFC 4791) zu `caldav.icloud.com` mit Apple-ID und **App-spezifischem Passwort** (das normale Apple-Passwort funktioniert nicht und wird nie verlangt). Widerruf jederzeit bei Apple; ein geändertes Apple-Passwort widerruft es ebenfalls → „Neu verbinden“ |
| Google und andere | Googles Geräte-Anmeldung erlaubt keinen Kalenderzugriff, eine normale OAuth-Anmeldung bräuchte einen Server von raum. → stattdessen die „Privatadresse im iCal-Format“ (nur lesen, ein Link je Kalender; bei Google mit „Zurücksetzen“ ungültig) bzw. Abo-Links (webcal/https) von Vereinen, Schulen, Feiertagen |
| Eingabe per Handy (QR) | Wie bei MOVA (`PhoneHandoff`): Seite im Heimnetz höchstens 10 Minuten, Port 8765, Einmal-Pfad `/k/…`, Schlüssel hinter `#`, Verschlüsselung im Browser. Links: mehrere nacheinander in einer Sitzung. Eintippen am Panel als Ausweg |
| Zugangsdaten | Apple-ID + App-Passwort bzw. Link AES-256-GCM-verschlüsselt im Keystore (`raum_secrets_v1`, Einträge `calendar.<Quelle>`); in den Einstellungen nur die gekürzte Apple-ID (a•••@icloud.com) bzw. der Rechnername des Links |
| Übertragene Daten | Alle 15 min: Kalenderliste und Termine von gestern bis +60 Tage, nur eingeschaltete Kalender. Basic-Auth nur innerhalb derselben Domain (Weiterleitungen zu fremden Rechnern ohne Zugangsdaten) |
| Datenhaltung | Termine im Speicher und als Zwischenstand in `no_backup/calendar_cache.json` (für Neustarts ohne Netz; nicht im Backup). „Entfernen“ löscht Zugang/Link und Termine der Quelle; Übergabe und Werksreset löschen alles |
| Transport | Eigener HTTP/1.1-Client über TLS-Socket (HttpURLConnection kennt PROPFIND/REPORT nicht), nur HTTPS, Zertifikats- und Namensprüfung (Endpoint-Identifikation + Androids HostnameVerifier), höchstens 16 MB je Antwort |

## Sonos im Heimnetz (lokal)

Auf Wunsch des Auftraggebers (11.11.2026) steuert raum. Sonos-Lautsprecher (Seite „Musik“, Reihe auf der Übersicht).
Das geschieht **lokal** über die UPnP-Schnittstelle der Lautsprecher – ohne Sonos-Konto, ohne Cloud. Sonos dokumentiert
diese Schnittstelle nicht offiziell; Home Assistant und SoCo nutzen dieselben Aufrufe. Musikdienste (z. B. YouTube Music)
spielen die Lautsprecher selbst über das in der Sonos-App verknüpfte Konto; raum. sieht keine Zugangsdaten. Die direkte
Suche in YouTube Music ist für Dritte gesperrt (Partner-Schnittstelle nur für Sonos) – raum. bietet stattdessen die
Sonos-Favoriten und -Wiedergabelisten an.

| Punkt | Umsetzung |
|---|---|
| Einwilligung | Ab Werk **an**, da nur im lokalen Netz; Einstellungen → Sonos schaltet es ab. Seite und Übersichtsreihe erscheinen nur, wenn Lautsprecher gefunden sind |
| Suche | SSDP (M-SEARCH an 239.255.255.250:1900, MulticastLock nur während der Suche), zuletzt bekannte und von Hand eingetragene Adressen – nur private/Link-lokale Adressen |
| Verkehr | HTTP/SOAP an Port 1400 der Lautsprecher (Klartext, siehe „Klartextverkehr“). Abfrage alle 2 s bei offener Musikseite, 5 s bei sichtbarer Übersichtsreihe, sonst 15 s |
| Befehle | Nur auf Nutzeraktion: Wiedergabe, Lautstärke, Gruppieren, Favorit starten; Favoriten im Protokoll |
| Cover | Laufende Titel: lokal über den Lautsprecher. Favoriten, deren Cover nur beim Musikdienst liegt: **ab Werk nicht geladen**; Schalter „Cover der Favoriten aus dem Internet laden“ (HTTPS, Server sehen die Internetadresse des Panels) |
| Datenhaltung | Gemerkte Adressen und Schalter in `raum_sonos`; „Übergabe vorbereiten“ und Werksreset löschen sie |
| Voraussetzung | In der Sonos-App muss UPnP eingeschaltet sein (Konto → Datenschutz und Sicherheit); sonst antworten die Lautsprecher mit 403 – raum. meldet das |

## Bewusste Abweichung: Administrator-PIN optional

Die Spezifikation verlangt die PIN als MUSS (ONB-004 „Administrator-PIN festlegen“, RST-003 „Reset mit PIN
bestätigen“, SYS-006 „Wartungsmodus nur mit PIN“). Auf Entscheidung des Auftraggebers (22.09.2026) ist die PIN
**optional**: Für ein Panel im eigenen Haushalt ohne Gäste/Mieter ist eine vergessene PIN das größere Risiko
(ohne Hintertür bleibt nur der Android-Werksreset).

Folgen ohne PIN:

| Risiko | Wirkung | Gegenmaßnahme |
|---|---|---|
| Jede Person am Panel öffnet den Wartungsmodus | Kiosk pausieren, Android-Einstellungen, ADB schalten, Device-Owner abgeben | Roter Hinweis im Wartungsmodus mit „PIN festlegen“, Hinweis in Einstellungen → Sicherheit, Protokolleintrag „Wartungsmodus ohne PIN geöffnet“ |
| Jede Person kann zurücksetzen | Datenverlust (Sicherung schützt) | Erklärdialog + zweite, ausdrückliche Bestätigung |
| **Wer zuerst eine PIN festlegt, wird Administrator** | Ein Gast/Mitbewohner kann die Bewohner aussperren | Nur durch Festlegen einer eigenen PIN vermeidbar; Hinweis beim Überspringen in der Einrichtung |
| Überspringen fällt später nicht auf | – | Protokolleintrag „Administrator-PIN bei der Einrichtung übersprungen“; Diagnosepaket enthält „Admin PIN set: false“ |

Empfehlung: Bei vermieteten Wohnungen, Ferienwohnungen und Übergaben an Dritte immer eine PIN festlegen. Soll die
PIN wieder Pflicht werden, genügt es, in der Einrichtung „Ohne PIN fortfahren“ zu entfernen und
`ApplianceViewModel.enterWithoutPin()` stets `false` liefern zu lassen.

## Restrisiken und Empfehlungen

1. **PIN-Länge**: 4 Ziffern sind durch die Sperre online gut geschützt, bei Zugriff auf die Datei (Root/ADB) aber
   offline in kurzer Zeit zu erraten. Deshalb ist ADB im Endkundenbetrieb zu deaktivieren; ggf. 6 Ziffern vorschreiben.
2. **Sicherungspasswort**: Mindestlänge 8 Zeichen. Wer das Passwort verliert, kann die Sicherung nicht wiederherstellen
   (gewollt).
3. **Signaturschlüssel**: Nur der Release-Schlüssel darf Updates erzeugen. Er gehört offline gesichert; ein Verlust
   macht weitere Updates ohne Neuinstallation unmöglich. Schlüsselrotation wird bewusst nicht unterstützt.
4. **Offen**: Eigene Hersteller-ID, Zertifizierung und DAC/PAI von einem gelisteten PKI-Anbieter (docs/VENDOR.md).
   Empfohlen: DAC-Schlüssel im Panel erzeugen (CSR); nur wenn der PKI-Anbieter das nicht kann, ein Paket mit
   unverschlüsseltem Schlüssel importieren und danach löschen.
   Fabric-Schlüssel sind seit
   2026-09-24 verschlüsselt (Keystore); wer Schlüssel nie im App-Speicher haben will, braucht einen eigenen
   Operational-Credentials-Issuer mit Keystore-Signatur – das erzwingt eine neue Fabric.
6. **Keystore-Verlust**: Geht der Keystore-Schlüssel verloren (z. B. Werksreset des Android-Systems), sind die
   Fabric-Schlüssel nicht mehr lesbar; raum. meldet das in den Einstellungen. Geräte müssen dann neu gekoppelt werden –
   wie bei jedem Verlust der Fabric.
5. **OTBR-REST ohne Authentisierung**: Die REST-API des OpenThread Border Routers liefert das Dataset jedem im LAN.
   Das ist eine Eigenschaft des Border Routers, nicht von raum.; wer das nicht möchte, schaltet die REST-API dort ab und
   gibt das Dataset in raum. von Hand ein.
