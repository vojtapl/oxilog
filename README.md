# OxiLog

<p align="center">
  <img src="docs/screenshot-live.png" alt="Live screen: SpO₂ and pulse with trend charts" width="300">
  &nbsp;&nbsp;
  <img src="docs/screenshot-recording.png" alt="A recording: summary statistics and the whole-recording chart" width="300">
</p>

An Android app that records a **PF-10AW** fingertip pulse oximeter over Bluetooth, for as long as you need,
shows the readings live, and keeps every reading safely on the phone.

The PF-10AW, made by Viatom, streams SpO₂, pulse, perfusion index and its pulse waveform
over Bluetooth LE. OxiLog was written because the vendor app sometimes recorded for hours and
then saved nothing, after the oximeter's battery ran flat or the connection dropped. OxiLog has
no "save" step that can fail: **every reading is written to disk the moment it arrives.**

> OxiLog is not affiliated with Viatom, the oximeter's maker.

## Download

Get `oxilog-1.0.apk` from the [latest release](https://github.com/vojtapl/oxilog/releases/latest) and
open it on your phone. Android asks you to allow installing apps from your browser or file manager.

## Requirements

- Android 8.0 (API 26) or newer with Bluetooth LE. Developed on Android 16.
- A PF-10AW oximeter. Other oximeters that use the same PC-60FW protocol over the Nordic UART
  service may work, but are untested.
- Close the vendor app while recording: the oximeter accepts only one connection at a time.

## Building

With the Gradle wrapper (needs JDK 17 or newer and the Android SDK, e.g. from Android Studio):

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

With Nix, the flake provides the JDK, Gradle and the Android SDK. `path:.` makes Nix read the
folder directly; it can't open this repository through git, because the repository uses SHA-256
hashes:

```sh
nix develop path:. --command gradle assembleDebug
```

## First run

1. Allow the Bluetooth (and notification) permission.
2. Tap the warnings shown in the app to turn off battery optimisation, so Android does not pause
   OxiLog during long recordings, and to allow "all files access", so recordings go to
   `/storage/emulated/0/OxiLog`. Without it they are saved in the app's own folder.
3. Switch the oximeter on with the app open and the screen on. OxiLog remembers this oximeter;
   from then on it can find it in the background with the screen off.

To delete a recording, long-press it in the list or use Delete on its screen.

## How it works

| file | role |
|---|---|
| `OximeterLink.kt` | Bluetooth LE: scanning, connecting, keep-alive, reconnecting |
| `OximeterProtocol.kt` | PC-60FW frame parser (CRC-8, parameter and waveform frames) |
| `RecordingService.kt` | foreground service: auto-record logic, resuming after a restart |
| `SessionWriter.kt` | CSV writing: flushed every line, synced to flash every 30 s, 15-minute chunks |
| `SessionData.kt` | reading recordings back, recording statistics |
| `Live.kt` | live state shared with the UI, history and waveform buffers |
| `MainActivity.kt`, `SessionActivity.kt`, `Charts.kt`, `Ui.kt` | the UI, built in code without XML layouts or extra libraries |

While waiting for the oximeter, OxiLog runs a low-power Bluetooth scan for the known oximeter's
address, which the Bluetooth chip handles without keeping the phone awake. While connected or
recording it holds a partial wake lock.

## Protocol notes

- The oximeter speaks the PC-60FW protocol over the Nordic UART service
  (`6e400001-b5a3-f393-e0a9-e50e24dcca9e`). Frames are `AA 55 0F len type payload crc8`.
- After notifications are enabled, the app asks the oximeter to stream parameters (type `0x84`)
  and the waveform (`0x85`), and sends a heartbeat (`0x80`) every 5 s.
- Parameter frames (type 1): SpO₂, pulse (16-bit little-endian), perfusion index, status flags,
  battery level (bits 6–7). Waveform frames (type 2): 5 samples, bit 7 marks a pulse beat.
- The device reports battery only as a level from 0 to 3; the percentage in the app is an estimate.

## License

MIT, see [LICENSE](LICENSE).
