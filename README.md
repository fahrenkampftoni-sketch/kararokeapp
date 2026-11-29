# Goldkehle (Android)

Mikrofon(e) über ein USB-Audiointerface → EQ, Kompressor, Delay, Reverb → wählbarer Ausgang.

## Funktionen
- Eingang wählbar (USB-Interface wird automatisch vorausgewählt), bis zu 8 Eingangskanäle mit Pegelanzeige;
  Mikrofon 1 und 2 lassen sich frei einem Eingang des Interface zuordnen, jeweils mit eigenem Gain
- Ausgang wählbar (Gerätelautsprecher, Kopfhörer, Bluetooth, HDMI, USB …)
- Low-Cut, 3-Band-EQ (Bässe / Mitten mit wählbarer Frequenz / Höhen)
- Kompressor (Threshold, Ratio, Attack, Release, Make-up) mit Anzeige der Pegelreduktion
- Delay (Zeit, Feedback, Anteil) und Reverb (Raumgröße, Dämpfung, Anteil)
- Master, Stumm, Pegelanzeigen, Limiter am Ausgang
- Tonhöhenanzeige: erkannte Note, Abweichung in Cent, laufende Tonhöhenkurve – in der App und als
  verschiebbares Overlay über anderen Apps (z. B. YouTube)
- Läuft als Vordergrund-Dienst weiter, während z. B. YouTube oder ein Karaoke-Player im Vordergrund ist
- Einstellungen werden gespeichert

## APK bauen

**Variante A – Android Studio:** Ordner öffnen, warten bis Gradle fertig ist, Handy per USB/WLAN-Debugging
verbinden, „Run". Beim ersten Mal lädt Android Studio NDK und CMake nach.

**Variante B – ohne Android Studio (GitHub):** Projekt in ein GitHub-Repository (Branch `main`) hochladen.
Der Workflow `.github/workflows/build.yml` baut die APK automatisch; sie liegt danach unter
*Actions → letzter Lauf → Artifacts → Goldkehle-apk*. Alle Builds sind mit demselben Schlüssel
(`app/goldkehle.jks`) signiert: Updates mit `adb install -r app-release.apk` über die alte Version
installieren, Einstellungen und Overlay-Erlaubnis bleiben erhalten.

**Kommandozeile:** `./gradlew assembleRelease` → `app/build/outputs/apk/release/`

Voraussetzung: Android 9 oder neuer. Läuft auch auf Mediaplayern / Android-TV-Boxen
(erscheint dort im TV-Launcher). Fehlt auf so einem Gerät die Einstellung „Über anderen Apps
einblenden“, lässt sich das Overlay per ADB freischalten:
`adb shell appops set de.essound.goldkehle SYSTEM_ALERT_WINDOW allow`

## Aufbau
- `app/src/main/cpp/dsp.h` – komplette Effektkette (plattformunabhängig)
- `app/src/main/cpp/engine.cpp` – AAudio-Full-Duplex-Engine + JNI
- `app/src/main/java/.../MainActivity.kt` – Oberfläche (Jetpack Compose)
- `app/src/main/java/.../AudioService.kt` – Vordergrund-Dienst und Overlay-Fenster
- `app/src/main/java/.../PitchView.kt` – Tonhöhenanzeige
- `app/src/main/java/.../Params.kt` – Parameterliste (Reihenfolge = `enum Param` in `dsp.h`)
- `hosttest/dsp_test.cpp` – Test der Effektkette am PC:
  `g++ -O2 -std=c++17 -Iapp/src/main/cpp hosttest/dsp_test.cpp -o dsp_test && ./dsp_test`
