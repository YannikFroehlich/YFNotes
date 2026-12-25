# YFNotes – Plan

Handschrift-Notizen für das Galaxy Tab S7+ (SM-T970, Android 13) mit S Pen. Gleiche Familie wie YFPaint: gleiches Design, gleicher Aufbau, Verteilung über den YFAppstore.

Stand: 02.12.2026. Entschieden: Seiten **und** endlose Leinwand (pro Notizbuch wählbar), erst lokal speichern (Sync später), v1 mit PDF-Import, Lasso und Formerkennung, Repo öffentlich.

## 1. Eckdaten

| Was | Wert |
|---|---|
| Name | YFNotes |
| Paket | `de.yfserver.notes` |
| Repo | `github.com/YannikFroehlich/YFNotes`, öffentlich, Branch `main`, Arbeit in Feature-Branches mit PR (wie YFPaint) |
| Sprache | Kotlin, minSdk 30, targetSdk 36, ein Modul ohne `app/`-Ordner (wie YFPaint) |
| UI | Views im Code, kein Compose, kein AppCompat. Schwebende Karten wie YFPaint, hell und dunkel (Graphit) |
| Farbe | Himmelblau `#29B6F6` (Logo, Akzent, Store-Farbe). Neben Gelb (YFPaint) eindeutig, im Store noch frei |
| Bibliotheken | `androidx.graphics:graphics-core` (Low-Latency-Schreiben). Striche, Radierer und Rendering selbst (Phase 1, wenig Code); `androidx.ink` und Bewegungsvorhersage nur, falls nötig. PDF über die Plattform (`PdfRenderer`, `PdfDocument`) |
| Test | Emulator `yftab13` (Android 13, Tablet, mit Play Store; Stift über `adb shell input stylus …`), echtes Gefühl nur auf dem Tablet |

## 2. Logo

Gewählt (02.12.2026): `design/logo.svg`. Gleiches YF-Monogramm mit Füller-Spitze wie YFPaint, gleiche Kachelform und Glyphenfarbe (`#1C1C1F`), auf Himmelblau `#29B6F6`. Rechts zwei blasse Heftlinien, die Spitze schreibt unten eine Linie Handschrift.

Umsetzung in Phase 0: als Android-Vektor (`ic_launcher_foreground.xml`, `logo.xml`, 72er-Raster wie YFPaint, monochrome für Android-13-Themensymbole), `icon.png` 512 px für den Store.

## 3. Datenmodell

Notizen werden als **Vektor-Striche** gespeichert, nicht als Pixel wie in YFPaint. Nur so bleibt Schrift beim Zoomen scharf, lassen sich Striche mit dem Lasso verschieben und einfärben, und der PDF-Export enthält echte Linien.

- `Notebook`: Name, Farbe, Art (`PAGES` oder `CANVAS`), Papier (leer, liniert, kariert, gepunktet), Seitenliste.
- `Page`: Größe (A4 hoch/quer bei `PAGES`; bei `CANVAS` eine einzige unbegrenzte Seite), optionaler PDF-Hintergrund (Datei + Seitennummer), Liste von Elementen.
- `Element`: `Stroke` (Punkte mit Druck, Neigung, Zeit; Pinsel; Farbe; Breite) oder `Shape` (erkannte Linie, Kreis, Rechteck, …, als Geometrie gespeichert).
- Undo/Redo als Operationen (hinzufügen, löschen, verschieben/skalieren, umfärben) pro Seite, nicht als Bilder.
- **Endlose Leinwand:** gleiches Modell, nur ohne Seitenrand; gezeichnet wird nur, was im Bild ist (Kacheln mit Cache, siehe 4.).

## 4. Zeichnen und Eingabe

- **Low-Latency:** Der laufende Strich geht über einen Front-Buffer (`LowLatencyCanvasView`) mit Bewegungsvorhersage, wie der `WetLayer` in YFPaint. Fertige Striche landen im Seiten-Cache.
- **Rendern:** Seite = Papier-Hintergrund + PDF-Bild (falls vorhanden) + Striche. Gecacht als Bitmap pro sichtbarer Seite/Kachel in passender Zoomstufe, beim Zoomen neu gerastert (scharf).
- **Stifte:** Füller (Druck → Breite), Kugelschreiber (gleichmäßig), Bleistift (Neigung, leicht körnig), Textmarker (halbtransparent, hinter der Schrift, gerade Kanten). Pro Stift Farbe und Breite; Farbpalette mit zuletzt benutzten Farben.
- **Radierer:** ganze Striche (Standard) oder Teile von Strichen. Treffer über die Ink-Geometrie.
- **S Pen:** Druck und Neigung; Seitentaste gedrückt = Radierer (wie in YFPaint). Handballen: Sobald ein Stift gesehen wurde, schreiben Finger nicht mehr, sie scrollen und zoomen. `FLAG_CANCELED` verwirft Handballen-Striche.
- **Gesten:** zwei Finger scrollen/zoomen, Tipp mit zwei Fingern = Rückgängig, mit drei Fingern = Wiederholen (wie in YFPaint).
- **Formerkennung:** Stift am Strichende kurz halten → Linie, Pfeil, Kreis/Ellipse, Rechteck, Dreieck. Logik aus YFPaint (`recognizeShape`) übernehmen und an Vektoren anpassen.
- **Lasso:** frei umranden → Auswahl mit Rahmen; verschieben, skalieren, drehen, Farbe ändern, duplizieren, löschen, auf andere Seite verschieben.

## 5. PDF

- **Import:** PDF wählen (Dateiauswahl) → wird ins Notizbuch kopiert, jede PDF-Seite wird eine Seite mit dem PDF als Hintergrund (`PdfRenderer`, in Zoomstufe gerastert). Die PDF-Datei wird als nicht vertrauenswürdig behandelt (Größen- und Seitenlimit, Fehler abfangen).
- **Export:** Notizbuch oder einzelne Seiten als PDF (`PdfDocument`): Striche als Vektorpfade, PDF-Hintergrund als Bild. Teilen über das Android-Teilen-Menü.
- Später: Seiten als PNG exportieren.

## 6. Speichern

- Ein Ordner pro Notizbuch im App-Speicher: `notebook.json` (Metadaten, Seitenliste), `page-<n>.bin` (Striche, kompakt binär), `thumb-<n>.png`, `pdf/` (importierte PDFs).
- Autosave kurz nach jeder Änderung und beim Verlassen, über eine Warteschlange und mit Temp-Datei + Umbenennen (wie YFPaint).
- Defekte Dateien nicht überschreiben, sondern umbenennen; beim Lesen Größen prüfen.
- **Backup:** alle Notizbücher als ZIP sichern und wiederherstellen (Wiederherstellen überschreibt nie).
- **Sync (Phase 4, umgesetzt):** nginx auf yfsrv1 (`~/services/notes-sync`, Port 8097, nur 192.168.178.0/24, kein Login, Daten im nächtlichen Offsite-Backup). Gleiche Ordnerstruktur unter `/notes/<id>/`, abgleichen pro Notizbuch über `modified` und `sync.json` (Stand beim letzten Sync), Konflikt = Kopie, Löschen = Papierkorb `/trash/`.

## 7. Oberfläche

- **Bibliothek:** Raster mit Notizbuch-Karten (Vorschau der ersten Seite, Name, Datum), neu, umbenennen, duplizieren, löschen, Farbe. Öffnen mit derselben Flug-Animation wie die YFPaint-Galerie.
- **Editor:** oben eine schwebende Leiste (Bibliothek, Name, Stifte, Radierer, Lasso, Rückgängig/Wiederholen, Seiten); links Farbe und Breite; Seitenübersicht als Panel rechts (Seiten hinzufügen, verschieben, löschen, Papier ändern).
- Bausteine aus YFPaint übernehmen: `island()`, `popover()`, `gridMenu()`, `SlidingPill`, `Motion` (Federn, `note()`), Farben über Getter für den Dunkelmodus.

## 8. Repo, Signatur, Release, Store

1. Lokal `Documents\Programmieren\YFNotes` (dieser Ordner) mit Gradle-Gerüst wie YFPaint, `.gitignore` (u. a. `keystore.properties`, `local.properties`, `*.jks`), `README.md` (Deutsch), `CLAUDE.md`.
2. GitHub-Repo `YannikFroehlich/YFNotes` anlegen (öffentlich) und pushen.
3. **Signaturschlüssel:** neuer Schlüssel `~/.android/yfnotes-release.jks` (PKCS12, Alias `yfnotes`). Repo-Secrets `ANDROID_KEYSTORE_BASE64` und `ANDROID_KEYSTORE_PASSWORD`. **Offline-Kopie nötig:** Geht der Schlüssel verloren, kann die App keine Updates mehr bekommen. Passt zum geplanten Ordner `Documents\Signaturschluessel`.
4. **Release-Workflow** `.github/workflows/release.yml` wie YFPaint: bei jedem Push auf `main` signiertes APK bauen, Release `latest` mit `YFNotes.apk` ersetzen; versionCode = Anzahl der Commits.
5. **Store:** in yf-apps eine Zeile in `apps.tsv` (`public  YannikFroehlich/YFNotes  YFNotes.apk`), `public/metadata/de.yfserver.notes.yml` (Name, Kurzbeschreibung, Beschreibung, Kategorie „Office“), `icon.png` und Screenshots, Farbe `'de.yfserver.notes': '#29b6f6'` in `COLORS` (`web/app.js`). Danach erscheint YFNotes automatisch im YFAppstore.

## 9. Phasen

**Phase 0 – Grundlagen**
- [x] Logo festlegen (`design/logo.svg`)
- [x] Logo als Vektor-Icon umsetzen
- [x] Gradle-Gerüst, Theme, leere Activity, Icon
- [x] GitHub-Repo, Signaturschlüssel, Secrets, Release-Workflow (erstes `latest`-Release)
- [x] Eintrag im YFAppstore

Phase 0 erledigt am 02.12.2026: Repo `YannikFroehlich/YFNotes`, Schlüssel `~/.android/yfnotes-release.jks` (SHA-256 `D7:8C:0D:2D:…:49:DB`), YFNotes 0.1.1 im YFAppstore (Kategorie Büro).

**Phase 1 – Schreiben (erste nutzbare Version)**
- [x] Datenmodell, Speichern/Laden, Autosave
- [x] Bibliothek mit Notizbüchern
- [x] Seiten-Modus (A4, Papiervorlagen), Scrollen/Zoomen
- [x] Low-Latency-Schreiben mit Füller, Kugelschreiber, Textmarker; Farben, Breiten
- [x] Radierer (ganze Striche), S-Pen-Taste, Handballen-Erkennung
- [x] Rückgängig/Wiederholen inkl. Fingertipps

**Phase 2 – v1 vollständig**
- [x] Endlose Leinwand (Kacheln, 1.0)
- [x] Lasso: verschieben, skalieren, drehen, umfärben, duplizieren, löschen, auf andere Seite verschieben
- [x] Formerkennung (Linie, Pfeil, Kreis/Ellipse, Rechteck, Dreieck)
- [x] PDF importieren und beschreiben, PDF & PNG exportieren (Teilen-Menü)
- [x] Teil-Radierer, Bleistift (mit Körnung und Neigung)
- [x] Backup/Wiederherstellen (ZIP)
- [x] Seitenübersicht (springen, einfügen, verschieben, löschen)

**Phase 3 – Feinschliff**
- [x] Animationen und Details wie YFPaint, Dunkelmodus prüfen
- [ ] Leistung bei vielen Seiten und großen PDFs auf dem Tablet (Emulator: 300-Seiten-PDF, Speicher begrenzt; Tablet fehlt)
- [x] README mit Bedienung und bekannten Grenzen, Store-Screenshots

**Phase 4 – später**
- [x] Sync/Backup zu yfsrv1 (Heimnetz/VPN)
- [x] Textfelder (Tastatur), Bilder einfügen (verschieben, Größe, drehen, Lasso)
- [x] Handschrift durchsuchen (Texterkennung auf dem Gerät via ML Kit Digital Ink, de-DE)

**Phase 5 – Ordnen und Werkzeuge**
- [x] Ordner, Tags und Anheften in der Bibliothek (in `notebook.json`, synchronisiert)
- [x] Seitenvorlagen: Cornell, To-do, Notenlinien, Wochenplaner (pro Notizbuch wie das Papier)
- [x] Stift-Favoriten (Art, Farbe, Stärke; pro Gerät)
- [x] Lineal (verschieben, drehen, Stift zieht an der Kante gerade Linien)
- [x] Bibliothek durchsuchen (Name, Ordner, Tags)
- [x] Lesezeichen und Inhaltsverzeichnis
- [x] Vorlage pro Seite (`papers` in `notebook.json`)
- [x] Notizbuch duplizieren (mit Inhalt oder leer als Vorlage)
- [x] Schnellnotiz (Schnelleinstellungs-Kachel und App-Shortcut, Notizbuch „Eingang“)
- [x] Lasso erfasst auch Texte; Kopieren und Einfügen zwischen Notizbüchern
- [x] Rückgängig für Seiten einfügen, verschieben, löschen
- [x] Dunkles Papier im Dunkelmodus (Schalter, helle Darstellung dunkler Tinte, Export bleibt hell oder auf Wunsch dunkel)
- [x] Laserpointer, Papierkorb (30 Tage), PDF an Notizbuch anhängen, Teilen an YFNotes (Bild/PDF)

## 10. Risiken und offene Punkte

- **Play Protect:** YFNotes braucht keine besonderen Rechte, sollte also nur den normalen „App scannen“-Dialog bekommen, nicht den harten Block wie der Store selbst.
- **Gefühl beim Schreiben:** Latenz, Glättung und Druckkurve lassen sich nur auf dem Tablet beurteilen. Dafür Kalibrier-Konstanten vorsehen (wie in YFPaint) und auf dem Tablet nachjustieren.
- **Endlose Leinwand:** braucht Kacheln und Begrenzung des Speichers; bewusst nach dem Seiten-Modus.
- **androidx.ink:** relativ neue Bibliothek. Falls etwas fehlt oder hakt, eigene Striche mit dem Renderer aus YFPaint als Ausweichweg.
