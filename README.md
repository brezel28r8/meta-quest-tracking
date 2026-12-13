# Quest Hand Lab

Test-App fuer die Meta Quest 3: eigenes Hand-Tracking auf dem Passthrough-Kamerabild,
mit Roh-gegen-Verarbeitet-Vergleich.

**Status: ungetestet.** Der Code wurde ohne Android SDK geschrieben und nie kompiliert oder auf
einer Quest ausgefuehrt. Rechne mit kleinen Compile-Fehlern oder Anpassungen beim ersten Build.

## Was die App zeigt

| Position | Inhalt |
|---|---|
| oben links | Kamerabild **roh** (live) + Overlay vom Tracking auf dem Rohbild (orange) |
| oben rechts | **verarbeitetes** Bild (aufgehellt, entrauscht) + Overlay vom Tracking auf diesem Bild (cyan) |
| unten | Status (ISO, Belichtung, FPS, Erkennungsrate roh vs. verarbeitet) und Schalter |

Das Hand-Modell ist **hohl und transparent**: nur Umriss von Fingern und Handflaeche,
dazu hohle Gelenkkreise. Das Kamerabild bleibt darunter sichtbar.

Die "Erkennungsrate" ist ein gleitender Mittelwert, wie oft im jeweiligen Bild mindestens eine Hand
gefunden wird. So siehst du direkt, ob die Aufhellung das Tracking verbessert.

## Wichtige Grenzen

- **Metas eingebautes Hand-Tracking wird nicht veraendert.** Die Tracking-Kameras der Quest sind fuer
  Apps gesperrt. Diese App nutzt die RGB-Passthrough-Kameras (Camera2, Horizon OS v74 oder neuer)
  und ein eigenes Tracking (MediaPipe Hand Landmarker). Die Ergebnisse gelten nur innerhalb der App.
- **Komplette Dunkelheit:** Die RGB-Kamera sieht ohne Licht nichts. Mehr ISO und Belichtung verstaerken
  nur Rauschen. Mit sehr wenig Restlicht (Display-Schein, Standby-LED, Kerze im Nebenraum) hilft die
  App, bei echter Schwaerze nicht.
- **Manuelle ISO/Belichtung:** Meta dokumentiert keine manuellen Kamera-Controls. Die App versucht
  manuelle Werte und faellt automatisch auf AE + maximale Belichtungskorrektur zurueck, wenn die Kamera
  sie ignoriert (steht dann im Status). Die Software-Aufhellung laeuft immer.
- Bildgroesse ist 1280x960 (falls vorhanden), intern wird auf 640 Pixel Breite herunterskaliert.

## APK bauen

### Variante A: GitHub Actions (kein Android Studio noetig)
1. Neues GitHub-Repository anlegen und den Inhalt dieses Ordners hochladen (inkl. `.github/`).
2. Im Tab **Actions** den Workflow **Build APK** laufen lassen (startet bei jedem Push automatisch).
3. Unter dem fertigen Lauf das Artefakt **QuestHandLab-debug-apk** herunterladen und entpacken.

### Variante B: Android Studio
1. Ordner oeffnen, Gradle-Sync abwarten (Internet noetig; das Hand-Modell `hand_landmarker.task`
   wird beim Build automatisch nach `app/src/main/assets/` geladen).
2. **Build > Build APK(s)**. Die Datei liegt in `app/build/outputs/apk/debug/app-debug.apk`.

### Variante C: Kommandozeile
JDK 17, Android SDK (Platform 34) und Gradle 8.9 installieren, dann:

    gradle :app:assembleDebug

## Auf die Quest installieren

1. Entwicklermodus in der Meta-Horizon-App am Handy aktivieren, Quest per USB verbinden und
   USB-Debugging in der Brille erlauben.
2. `adb install -r app-debug.apk`
3. In der Quest: Mediathek > Alle > Herkunft **Unbekannte Quellen** > **Quest Hand Lab**.
4. Beim ersten Start Kamera-Berechtigung erlauben (Dialog "Zugriff auf Headset-Kameras").
   Passthrough muss in der Quest aktiv sein.

## Aufbau

- `QuestCamera.kt`: Camera2, findet die linke Passthrough-Kamera ueber die Meta-Vendor-Tags,
  regelt bei Dunkelheit ISO/Belichtung hoch (erst Zeit bis 1/30 s, dann ISO, dann bis 50 ms).
- `FrameProcessor.kt`: YUV nach RGB, zeitliche Mittelung, Auto-Gain + Gamma, leichte Glaettung.
- `HandTracker.kt`: MediaPipe Hand Landmarker (2 Haende, niedrige Schwellen fuer dunkle Bilder).
- `PaneView.kt`: Bildanzeige und hohles Hand-Modell (Aussenform zeichnen, Innenform per CLEAR ausstanzen).
- `MainActivity.kt`: Oberflaeche, Berechtigungen, Verkabelung.

## Feinabstimmung (Konstanten)

- `QuestCamera.kt`: `DARK_ENTER` (ab welcher Helligkeit manuell geregelt wird), `HARD_MAX_EXP_NS`
  (laengste Belichtung, mehr = heller aber ruckeliger und unschaerfer bei Bewegung).
- `FrameProcessor.kt`: `TARGET_MEAN`, `MAX_GAIN`, `GAMMA`.
- `HandTracker.kt`: Erkennungs-Schwellen (0.35).
