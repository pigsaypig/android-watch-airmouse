# Watch Air Mouse

A Wear OS app (target: Pixel Watch 4) that turns the watch into a Bluetooth air mouse
for Windows, Android, macOS and iPad: no software needed on the host.

## Status: Phase 0, HID feasibility test

The current app only checks whether the watch can act as a Bluetooth mouse.
It shows each step on screen:

1. Bluetooth on
2. HID Device profile available  ← the big unknown on Wear OS
3. Registered as a mouse
4. A host connects
5. Test buttons (nudge, square, click, scroll) move the host's pointer

## Planned controls (Phase 1)

| Action | Input |
|---|---|
| Move pointer | Gyro "laser pointer" |
| Left click | Single pinch |
| Right click | Double pinch |
| Scroll up / down | Quick wrist turn outward / inward |
| Fallback | Tap screen to click |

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
