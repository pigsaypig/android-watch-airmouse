# Watch Air Mouse

A Wear OS app (target: Pixel Watch 4) that turns the watch into a Bluetooth air mouse
for Windows, Android, macOS and iPad: no software needed on the host.

## Status: v0.3, first motion version

Phase 0 proved the Pixel Watch 4 can act as a Bluetooth HID mouse (works with a Windows PC).

| Action | Input |
|---|---|
| Start / pause pointing | Hold the watch screen |
| Move pointer | Rotate wrist/arm like a laser pointer (gyro, gravity-relative) |
| Left click | Single pinch (or tap the screen) |
| Right click | Double pinch |
| Scroll up / down | Quick wrist turn outward / inward (or the crown) |

Settings (on the watch) has a live sensor readout, pinch calibration, speed,
thresholds and invert switches.

## Layout

- `core/`: pure Kotlin motion engine (pointer math, pinch and wrist-turn detection) with JVM unit tests
- `app/`: Wear OS app: Bluetooth HID mouse (`HidController`), foreground service, sensors (`MotionController`), screens

## Getting the APK

Every push to `main` builds the app on GitHub Actions and publishes it to the
**latest** release: Releases → latest → `watch-airmouse.apk`.

## Installing on the watch from a phone

1. Watch: Settings → System → About → Versions → tap **Build number** 7 times.
2. Watch: Settings → Developer options → turn on **ADB debugging** and **Wireless debugging**.
   Keep the watch and phone on the same Wi-Fi.
3. Phone: install a Wear OS sideloading app (e.g. *Bugjaeger* or *Wear Installer 2*).
4. Pair the installer with the watch using the pairing code shown under
   Wireless debugging → *Pair new device*, then install `watch-airmouse.apk`.
