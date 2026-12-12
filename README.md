# Watch Air Mouse

A Wear OS app (target: Pixel Watch 4) that turns the watch into a Bluetooth air mouse
for Windows, Android, macOS and iPad: no software needed on the host.

## Status: v0.7

Two modes (Settings → Mode):

**Air mode**

| Action | Input |
|---|---|
| Start / pause pointing | Hold the watch screen |
| Move pointer | Point with arm/wrist like a laser pointer (linear, no acceleration) |
| Left click | 1 pinch (or tap the screen) |
| Right click | 2 quick pinches |
| Scroll down / up | Tilt the watch face toward the ceiling (past 70°) / floor (past 35°) and hold; back toward sideways stops |

Neutral pose: left wrist, thumb up, watch face pointing sideways. "Right-hand
wearer" flips the up/down pointer axis for a watch on the right wrist with the
crown toward the elbow.

**Trackpad mode**: drag = move, tap = left, double tap = right,
two-finger tap = middle, crown = scroll.

The watch buzzes on every click it sends (once left, twice right).

Main screen: mode switch (Trackpad/Air) bottom-left, Settings bottom-right.
Pinch calibration first measures the jolts of normal arm movement, then your
pinches. Pinch detection is the simple v0.3 rule by default (jolt above the
threshold while the arm isn't swinging fast); four optional strict checks
(stand out from movement, short tap, wrist still, same direction) can be
turned on in Settings to cut false clicks.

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
