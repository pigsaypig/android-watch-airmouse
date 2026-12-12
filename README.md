# Watch Air Mouse

A Wear OS app (target: Pixel Watch 4) that turns the watch into a Bluetooth air mouse
for Windows, Android, macOS and iPad: no software needed on the host.

## Status: v0.4

| Action | Input |
|---|---|
| Start / pause pointing | Hold the watch screen |
| Move pointer | Point with arm/wrist like a laser pointer (linear, no acceleration) |
| Left click | 1 pinch (or tap the screen) |
| Right click | 2 quick pinches |
| Centre pointer | 5 quick pinches (absolute HID report; re-pair after updating to v0.4) |
| Scroll | Turn wrist outward (up) / inward (down) and hold; turn back to stop. Crown also scrolls |

Pinch detection checks each jolt: strong enough, quiet just before, short,
little wrist rotation, and (after calibration) the same direction as your
calibrated pinches. Settings shows the features and verdict of the last jolt.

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
