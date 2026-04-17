# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Repository Nature

This repo is **not a buildable project** — it is a patch distribution for the LineageOS 23.2 (Android 14) source tree on Pixel 9 Pro XL (`komodo`). It ships:

- Two full Java source files that land as **new** files inside the AOSP tree: `FakeLocationManager.java` (system_server singleton) and `FakeLocationTile.java` (SystemUI QS tile).
- One vector drawable (`ic_fake_location.xml`) for the QS tile.
- Four `.patch` files (`0001`–`0004`), one per target git repo: `frameworks/base`, `packages/services/Telephony`, `packages/modules/Wifi`, `packages/modules/Connectivity`.
- `install_fake_location_v3.sh` — an alternate, script-based applier that edits target files in place via inline Python (used when patches don't cleanly apply on a different LineageOS revision).

There is no Gradle/Make config, no tests, and no CI. The Java files in this repo are only exercised after being copied into a LineageOS source tree and building `services.jar` / `SystemUI.apk` / `TeleService.apk`.

## Applying, Building, Flashing

The full workflow lives in `README.md`. Summary of the commands you'll actually run:

```bash
# Apply (preferred: patches)
cd $ANDROID_BUILD_TOP/frameworks/base           && git apply /path/to/0001-frameworks-base-FakeLocation-v3.patch
cd $ANDROID_BUILD_TOP/packages/services/Telephony   && git apply /path/to/0002-Telephony-FakeLocation-v3.patch
cd $ANDROID_BUILD_TOP/packages/modules/Wifi         && git apply /path/to/0003-Wifi-FakeLocation-v3.patch
cd $ANDROID_BUILD_TOP/packages/modules/Connectivity && git apply /path/to/0004-Connectivity-FakeLocation-v3.patch

# Apply (fallback: script re-derives edits via regex when patch context has drifted)
./install_fake_location_v3.sh $ANDROID_BUILD_TOP

# If git apply rejects hunks:
git apply --reject --whitespace=fix /path/to/patch   # resolve .rej files manually

# Build (incremental — much faster than a full ROM)
source build/envsetup.sh && breakfast komodo
mka services          # services.jar — for anything under frameworks/base/services/
mka SystemUI          # SystemUI.apk — for the QS tile / resources
mka TeleService       # TeleService.apk — for the Telephony patch
mka bacon             # full ROM (only if flashing a fresh image)

# Flash incrementally (no OTA)
adb root && adb remount
adb push out/target/product/komodo/system/framework/services.jar  /system/framework/services.jar
adb shell rm -f /system/framework/oat/arm64/services.{odex,vdex,art}
adb push out/target/product/komodo/system_ext/priv-app/SystemUI/SystemUI.apk /system_ext/priv-app/SystemUI/SystemUI.apk
adb shell rm -f /system_ext/priv-app/SystemUI/oat/arm64/SystemUI.{odex,vdex}
adb push out/target/product/komodo/system_priv-app/TeleService/TeleService.apk /system/priv-app/TeleService/TeleService.apk
adb reboot
```

Runtime toggle (for debugging / end user):

```bash
adb shell settings put global fake_location_coords "39.9042,116.4074"   # activate
adb shell settings delete global fake_location_coords                   # deactivate
adb logcat -s FakeLocation:D FakeLocationManager:D                      # trace
```

There are no unit tests in this repo; verification is end-to-end on device via logcat and a target app like Baidu Maps.

## Architecture — What the Patches Actually Do

The activation key is `Settings.Global["fake_location_coords"] = "lat,lng"`. A single singleton in `system_server` (`FakeLocationManager`) reads it once and caches, with a `ContentObserver` invalidating the cache on write (`FakeLocationManager.java:99-110`). Every location source in the framework is patched to consult this singleton and replace/suppress data before it leaves `system_server`.

The interception fan-out (`README.md` has the full diagram):

- **`LocationManagerService.getLastLocation()`** — returns a freshly synthesized `Location` for the requested provider.
- **`LocationProviderManager.onReportLocation()`** — wraps incoming `LocationResult` batches so gps/network/passive callbacks all see fakes.
- **`GnssLocationProvider`** — two-part patch: `handleReportLocation()` replaces HAL-delivered fixes, and `onSetRequest()` starts a `mFakeLocationRunnable` that re-delivers a fake fix every `max(requestedInterval, 1000)` ms. The runnable is critical: without it, indoor clients (no satellite signal) receive zero callbacks and time out with "定位失败".
- **`GnssManagerService` / `GnssNmeaProvider`** — replaces NMEA with synthetic `$GPGGA`/`$GPRMC` generated from the same drift snapshot as the `Location` (see `mHasLastFakePos` handoff in `FakeLocationManager.createFakeNmeaSentences()`).
- **`GnssMeasurementsProvider` / `GnssNavigationMessageProvider`** — early-returns the callback.
- **`ConnectivityService.createWithSensitiveInfoSanitizedIfNecessaryWhenParceled`** — redacts `WifiInfo` BSSID/SSID/MAC via `REDACT_FOR_ACCESS_FINE_LOCATION | REDACT_FOR_LOCAL_MAC_ADDRESS` before `NetworkCapabilities` is parcelled to apps.
- **`WifiServiceImpl.getScanResults()` + `startScan()`** — returns an empty list / no-op.
- **`PhoneInterfaceManager.getAllCellInfo()` / `getCachedCellInfo()` / `requestCellInfoUpdateInternal()`** — suppresses cell-tower data. This is the **root-cause patch** for Baidu Maps: Baidu's cloud positioning (LBS) achieves <50 m accuracy from cell fingerprints alone, even without a SIM, so spoofing only GPS is insufficient.

Every injection point uses a comment fence `// >>> FakeLocation v3 … // <<< FakeLocation v3` — grep for this when tracking down a specific patch or verifying application.

### Context gotcha — `isFakeActive()` static helper

`GnssMeasurementsProvider` and `GnssNavigationMessageProvider` run in `system_server` where `ActivityThread.currentApplication()` returns `null`. The earlier pattern `FakeLocationManager.getInstance(ctx).isFakeLocationActive()` silently did nothing. Use the context-free static at `FakeLocationManager.java:119-123` instead:

```java
public static boolean isFakeActive() {
    FakeLocationManager inst = sInstance;
    return inst != null && inst.isFakeLocationActive();
}
```

The `install_fake_location_v3.sh` script (steps 5/6) still emits the `getInstance(ActivityThread.currentApplication())` pattern — if you regenerate patches from scratch, prefer the static helper for these two providers.

### Location realism

`FakeLocationManager` adds ±2–5 m uniform jitter per fix, plus slow drift (≤2 m every 10–20 s, clamped to 10 m total offset from the configured base). Accuracy is randomized 5–12 m, satellite count 8–13, and `mockProvider` is stripped from `extras`. `createFakeLocation()` and `createFakeNmeaSentences()` share the last-computed position via `mLastFakeLat/mLastFakeLng/mHasLastFakePos` so the NMEA string agrees with the `Location` object in the same tick.

### QS Tile integration

`FakeLocationTile.java` (`TILE_SPEC = "fake_location"`) is a standard `QSTileImpl<BooleanState>`. Wiring it in requires three non-obvious edits to SystemUI that the script tries to automate but may need hand-fixing:

1. `SystemUI/res/values/config.xml` — append `fake_location` to the `quick_settings_tiles_stock` list, otherwise the tile is invisible in the QS editor.
2. `SystemUI/res/values/strings.xml` — Chinese UI strings (`quick_settings_fake_location_label`, `fake_location_dialog_title`, `fake_location_error_*`, etc.).
3. Dagger binding in the SystemUI tile module (Kotlin `LineageModule.kt` or a Java tile module — the installer locates it by grepping for `CaffeineTile` and duplicates the binding, plus `QSTileConfig`). If the installer prints `WARNING: Could not auto-find Dagger module`, you have to add the binding by hand.

The tile dialog uses `WindowManager.LayoutParams.TYPE_STATUS_BAR_ADDITIONAL` so it renders over the QS panel.

## Key Conventions

- **Mark every framework edit with the `// >>> FakeLocation v3` / `// <<< FakeLocation v3` fence.** The install script, idempotency checks, and troubleshooting all rely on a single `grep FakeLocation` telling the truth about whether a file is patched.
- **Never read the Settings key from a hot path without going through `FakeLocationManager`** — the singleton caches the parsed `(lat, lng)` and relies on its `ContentObserver` for invalidation. Direct `Settings.Global.getString` calls on every report would regress to the v1/v2 file-poll cost. (The `ConnectivityService` and `WifiServiceImpl` patches do read the raw Settings string directly; that's intentional because those paths are not on the GPS fix hot loop, but don't extend the pattern elsewhere.)
- **Keep UI strings Chinese.** The tile labels, dialog title, hint, and all error codes (`empty` / `format` / `number` / `lat` / `lng`) are user-visible in Chinese; don't translate them without checking with the user.
- **Don't add a mock-provider marker.** `applyFakeLocation()` explicitly removes `extras.mockProvider` so apps can't detect the spoof via the standard flag.
- **Location must stay ON at the OS level** for the patch to behave (apps like Baidu short-circuit if the system location switch is off). The framework interception is independent, but do not change that contract.
- Target SDK is Android 14 / LineageOS 23.2 on `komodo`. When touching framework APIs verify against that level (e.g. `NetworkCapabilities.Builder.setTransportInfo`, `WifiInfo.makeCopy(redactions)`).
