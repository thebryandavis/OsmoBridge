# OsmoBridge

I picked up a DJI Osmo Mobile 8 for an upcoming trip and quickly realized I didn't want to haul around the ~750 MB DJI Mimo app just to use the gimbal's buttons. I love my phone's native Pixel Camera app, and all I really wanted was to hit shutter, flip lenses, swap between photo and video, and zoom from the handle without juggling another camera app.

So I put together **OsmoBridge** — a quick, no-frills weekend project to simplify my trip setup. It's a tiny (~40.5 KB) pure-Java Android app with zero Gradle, zero third-party dependencies, and zero internet permissions. It runs completely locally on the phone.

## What works

- **Shutter / Record (1x):** Launches your native camera app if you're on the home screen or another app. Inside the camera, it triggers photo capture or starts/stops video recording (using a direct touch tap so Compose-based buttons like Pixel Camera's video record button respond reliably).
- **Switch button `⇄` (1x):** Flips between front and rear cameras.
- **Switch button `⇄` (3x):** Toggles between Photo and Video modes.
- **Side Wheel zoom:** Smoothly glides Pixel Camera's zoom ruler from wheel press-down to release with a progressive speed curve (gentle fine nudges on small turns, faster sweep on longer holds), zero per-step UI-tree stalls, and a `90 ms` reverse-bounce filter to ignore the wheel's mechanical snapback.
- **Intent fallback mode:** If Accessibility is turned off or blocked by a work profile policy, basic launch / camera flip / Photo↔Video switching still works through standard Android camera intents.
- **Live event log:** Minimal dark screen with Connect/Disconnect, permission shortcuts, and a live scrolling log so you can see every BLE packet, dedup hit, and button action.

## How it works

Even without DJI Mimo installed or running, the Osmo Mobile 8 exposes two live BLE channels at the same time once paired:

1. **Standard BLE HID (`0x1812` → `0x2a4d`):**
   - Shutter/Record (`KEYCODE_VOLUME_UP` — OsmoBridge only intercepts it when the input device name matches `OM8`/`Osmo`, so your phone's physical volume buttons behave normally).
   - Switch `⇄` 1x (Linux `KEY_VIDEO_NEXT`, scan code `241`, unmapped in Android's `Generic.kl`).
   - Switch `⇄` 3x (Linux `KEY_VCR2`, scan code `380`, commented out in `Generic.kl`).
   - Side Wheel rotate (`KEYCODE_ZOOM_IN` / `KEYCODE_ZOOM_OUT`). The OM8 holds `ACTION_DOWN` for the duration of the turn and sends `ACTION_UP` when you stop, with no synthetic key repeats under Android Accessibility.
2. **DJI DUML v1 over BLE GATT (`0xfff0` → `0xfff4` Notify):**
   - Streams `cmdSet 0x04` / `cmdId 0x57` (`gimbal_handheld_stick_state_push`) with standard `0x55` SOF framing, CRC-8 header (`0x77` init, reflected poly `0x8C`), and CRC-16 trailer (`0x3692` init, reflected poly `0x8408`).

`OsmoBleService` parses the DUML stream with edge-triggered button decoding, `OsmoAccessibilityService` catches the unmapped HID scan codes and drives the camera UI, and `OsmoBridgeState` deduplicates events across both channels within a `350 ms` window so a single press never fires twice.

Everything stays on-device — `INTERNET` isn't even declared in `AndroidManifest.xml`.

## Build & sideload

You don't need Android Studio or Gradle. Just a JDK (17, 20, or 21) and the Android SDK command-line tools (`aapt2`, `d8`, `zipalign`, `apksigner`, `android.jar`, and `adb`).

### 1. Run the parser unit tests (optional)

```bash
mkdir -p build/test-obj
javac --release 11 -d build/test-obj \
  src/com/osmobridge/om8/OsmoEvent.java \
  src/com/osmobridge/om8/DumlParser.java \
  test/DumlParserTest.java
java -cp build/test-obj DumlParserTest
```

### 2. Build and sign the debug APK

```bash
./build_apk.sh
```

The script compiles resources with `aapt2`, compiles Java targeting bytecode 11, dexes with `d8`, packages and aligns the APK, generates a local `debug.keystore` on first run, signs with `apksigner`, verifies the signature, and writes `build/OsmoBridge-debug.apk` (~40.5 KB).

### 3. Install and grant permissions over ADB

Make sure your Osmo Mobile 8 is paired in your phone's Bluetooth settings, then run:

```bash
adb install -r build/OsmoBridge-debug.apk
adb shell pm grant com.osmobridge.om8 android.permission.BLUETOOTH_CONNECT
adb shell pm grant com.osmobridge.om8 android.permission.BLUETOOTH_SCAN
adb shell pm grant com.osmobridge.om8 android.permission.POST_NOTIFICATIONS
```

On newer Android versions (Android 13+), sideloaded apps have Accessibility blocked as a "restricted setting" until you allow it — you can either toggle it from App Info or run:

```bash
adb shell appops set com.osmobridge.om8 ACCESS_RESTRICTED_SETTINGS allow
```

### 4. Turn it on

1. Open **OsmoBridge** on your phone.
2. Tap **Accessibility** and turn on **OsmoBridge Gimbal Control**.
3. Go back to **OsmoBridge**, power on your OM8 gimbal, and tap **Connect** (wait for `Streaming DUML`).
4. Jump into your native camera app and go shoot.

## Notes on camera compatibility

I tuned the UI selectors on a Google Pixel 10a running **Pixel Camera** (`com.google.android.GoogleCamera`):

- Shutter / Video record: `ComposeShutter` (dispatches a `55 ms` touch gesture at the button center)
- Front/back switch: `com.google.android.GoogleCamera:id/camera_switch_button`
- Photo / Video supermode toggle: `camera_supermode` / `video_supermode` (using `isChecked()`)
- Zoom ruler: continuous horizontal drag on `zoom_toggle_row` (with cached coordinates when the ruler expands)

If you're using a different phone or camera app, `OsmoAccessibilityService` already includes fallback ID/content-description matchers and a two-finger pinch zoom fallback anchored in the upper viewfinder — plus `IntentCameraController` if Accessibility isn't available.

## License

MIT — see [LICENSE](LICENSE).
