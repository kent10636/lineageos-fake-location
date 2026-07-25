# FakeLocation — LineageOS 23.2 System-Level GPS Spoofing

A complete system-level fake location subsystem for **LineageOS 23.2 (Android 16)** on **Redmi K40 (`alioth`)**. Intercepts location data paths at the framework / system service layer — no root app, no mock-location developer option, no per-app configuration.

> **Verified source tree:** LineageOS 23.2 / Android 16 (SDK 36) / `alioth`  
> **Activation key:** `Settings.Global["fake_location_coords"]`  
> **History:** Originally developed on Pixel 9 Pro XL (`komodo`); patches regenerated against the local `alioth` tree so `git apply` is clean.

中文说明见 [README.zh.md](README.zh.md)。

---

## Features

- Stable fake GPS for **all apps**, including aggressive LBS clients (e.g. Baidu Maps)
- Blocks real-location bypass paths: GPS HAL, cell towers, Wi-Fi scan, GNSS measurements, NMEA, WifiInfo in NetworkCapabilities
- Quick Settings tile for on-device control (no computer required)
- Realistic jitter (±2–5 m) and slow drift
- When active: forces Wi-Fi / BLE “scan always” off so SDKs see a clean “scanning disabled” state

---

## Architecture

```
Settings.Global["fake_location_coords"] = "lat,lng"
        │
        ▼
FakeLocationManager (singleton, system_server)
        │
        ├─► LocationManagerService.getLastLocation()          [intercept]
        ├─► LocationProviderManager.onReportLocation()        [replace]
        ├─► GnssLocationProvider.handleReportLocation()       [replace at HAL]
        ├─► GnssLocationProvider.onSetRequest()               [inject loop]
        ├─► GnssNmeaProvider                                  [synthetic NMEA]
        ├─► GnssMeasurementsProvider                          [suppress]
        ├─► GnssNavigationMessageProvider                     [suppress]
        ├─► ConnectivityService (NetworkCapabilities/WifiInfo)[redact]
        ├─► WifiServiceImpl.getScanResults() / startScan()    [suppress]
        └─► PhoneInterfaceManager (cell info APIs)            [suppress]
```

---

## Repository contents

This is **not** a standalone Android app. It is a patch distribution:

| Path | Role |
|------|------|
| `0001-frameworks-base-FakeLocation.patch` | `frameworks/base` (core + SystemUI tile) |
| `0002-Telephony-FakeLocation.patch` | `packages/services/Telephony` |
| `0003-Wifi-FakeLocation.patch` | `packages/modules/Wifi` |
| `0004-Connectivity-FakeLocation.patch` | `packages/modules/Connectivity` |
| `install_fake_location.sh` | Applies / checks / reverses the four patches |
| `FakeLocationManager.java` | Reference copy of the new system_server class |
| `FakeLocationTile.java` / `ic_fake_location.xml` | Reference copies for the QS tile |

Standalone `.java` / `.xml` files are **references** kept in sync with patch `0001`. Prefer applying patches (or the installer) rather than hand-copying files.

---

## Modified files (in the Lineage tree)

### `frameworks/base`

| File | Change |
|------|--------|
| `services/core/java/com/android/server/location/FakeLocationManager.java` | **NEW** core singleton |
| `.../LocationManagerService.java` | Fake `getLastLocation()` |
| `.../provider/LocationProviderManager.java` | Fake `onReportLocation()` |
| `.../gnss/GnssLocationProvider.java` | HAL replace + injection loop |
| `.../gnss/GnssMeasurementsProvider.java` | Suppress (`isFakeActive()`) |
| `.../gnss/GnssNavigationMessageProvider.java` | Suppress (`isFakeActive()`) |
| `.../gnss/GnssNmeaProvider.java` | Synthetic NMEA |
| `packages/SystemUI/.../FakeLocationTile.java` | **NEW** QS tile |
| `packages/SystemUI/.../LineageModule.kt` | Dagger / QSTileConfig |
| `packages/SystemUI/res/drawable/ic_fake_location.xml` | **NEW** icon |
| `packages/SystemUI/res/values/strings.xml` | Chinese UI strings |
| `packages/SystemUI/res/values/config.xml` | `fake_location` in stock tiles |

### Other repos

| Repo | File | Change |
|------|------|--------|
| `packages/services/Telephony` | `PhoneInterfaceManager.java` | Suppress cell location / cell info |
| `packages/modules/Wifi` | `WifiServiceImpl.java` | Empty scan results; `startScan()` → false |
| `packages/modules/Connectivity` | `ConnectivityService.java` | Redact WifiInfo in NetworkCapabilities |

---

## Apply patches

### Prerequisites

- LineageOS **23.2** source for **`alioth`** (or another device; framework patches are device-agnostic)
- Build env ready (`envsetup.sh`, `breakfast <device>`)

### Option A — installer (recommended)

```bash
# Default root: ~/android/lineage
./install_fake_location.sh

# Or explicit root / device name (product path hints only)
./install_fake_location.sh /path/to/lineage
FAKE_LOCATION_DEVICE=alioth ./install_fake_location.sh /path/to/lineage

# Dry-run
./install_fake_location.sh --check

# Remove patches
./install_fake_location.sh --reverse
```

### Option B — manual `git apply`

```bash
cd $ANDROID_BUILD_TOP

cd frameworks/base
git apply /path/to/0001-frameworks-base-FakeLocation.patch
cd $ANDROID_BUILD_TOP

cd packages/services/Telephony
git apply /path/to/0002-Telephony-FakeLocation.patch
cd $ANDROID_BUILD_TOP

cd packages/modules/Wifi
git apply /path/to/0003-Wifi-FakeLocation.patch
cd $ANDROID_BUILD_TOP

cd packages/modules/Connectivity
git apply /path/to/0004-Connectivity-FakeLocation.patch
cd $ANDROID_BUILD_TOP
```

If a future `repo sync` drifts context:

```bash
git apply --reject --whitespace=fix /path/to/patch
# Resolve any *.rej files manually
```

---

## Build & flash (`alioth`)

### Full ROM (recommended)

Wifi (`com.android.wifi`) and Connectivity/tethering (`com.android.tethering`) ship as **APEX** modules. A full image is the reliable way to pick up `0003` / `0004`.

```bash
source build/envsetup.sh
breakfast alioth
mka bacon
# or: brunch alioth
```

Flash the zip under:

```text
out/target/product/alioth/lineage-*.zip
```

(Use your existing Recovery / sideload flow, same as a normal Lineage update.)

### Incremental (partial)

Useful while iterating on GPS / QS only — **does not** update Wifi/Connectivity APEX:

```bash
mka services SystemUI TeleService

adb root && adb remount
adb push out/target/product/alioth/system/framework/services.jar \
  /system/framework/services.jar
adb shell rm -f /system/framework/oat/arm64/services.{odex,vdex,art}

adb push out/target/product/alioth/system_ext/priv-app/SystemUI/SystemUI.apk \
  /system_ext/priv-app/SystemUI/SystemUI.apk
adb shell rm -f /system_ext/priv-app/SystemUI/oat/arm64/SystemUI.{odex,vdex}

adb push out/target/product/alioth/system/priv-app/TeleService/TeleService.apk \
  /system/priv-app/TeleService/TeleService.apk

adb reboot
```

---

## Usage

### Quick Settings tile

1. Pull down twice → **Edit**
2. Find **「伪造位置」** → drag into the panel
3. **Tap** (off) → enter `lat,lng` → OK
4. **Tap** (on) → deactivate
5. **Long-press** → edit coordinates while active

Example: `39.9042,116.4074` (Tiananmen Square)

### ADB

```bash
adb shell settings put global fake_location_coords "39.9042,116.4074"
adb shell settings delete global fake_location_coords
adb logcat -s FakeLocation:D FakeLocationManager:D
```

### Notes

- Keep the system **Location / GPS switch ON**. Many apps refuse to run if it is off; the framework still replaces real data while fake is active.

---

## Bypass inventory

| Path | Blocked by |
|------|------------|
| `getLastLocation()` | `LocationManagerService` |
| `requestLocationUpdates()` | `LocationProviderManager` + GNSS inject loop |
| GPS HAL fix | `GnssLocationProvider.handleReportLocation` |
| Indoor / no-fix inject | `onSetRequest` + `mFakeLocationRunnable` |
| NMEA | `GnssNmeaProvider` |
| Raw GNSS / nav messages | Measurements / NavigationMessage providers |
| Cell towers | `PhoneInterfaceManager` |
| Wi-Fi scan | `WifiServiceImpl` (+ scan-always toggle in manager) |
| WifiInfo in NC | `ConnectivityService` (modules) |

---

## Design notes

### Why `Settings.Global`?

Survives reboot, ContentObserver invalidation, no SELinux file path, writable from the QS tile without storage permissions.

### Why `isFakeActive()` static helper?

`GnssMeasurementsProvider` / `GnssNavigationMessageProvider` run in `system_server` where `ActivityThread.currentApplication()` can be null. The static helper uses the already-created singleton.

### Why Telephony + Wifi patches?

Cloud LBS can locate from cell / Wi-Fi fingerprints without GPS. Empty Wi-Fi results with scanning still “enabled” can also make some SDKs reject the GPS fix; `startScan()` returns false and scan-always is cleared while fake is active.

### Device portability

Patches touch only common framework / mainline module code. For another device, keep the same four patches and change `breakfast <codename>` / `out/target/product/<codename>/`.

---

## Troubleshooting

| Symptom | Check |
|---------|--------|
| No QS tile | `quick_settings_tiles_stock` contains `fake_location`; rebuild/push SystemUI |
| App shows “定位失败” | Location toggle is ON; look for `fake loop started` in logcat |
| Still real location | Telephony / Wifi / Connectivity patches applied; full ROM flashed if APEX unchanged |
| `git apply` fails after sync | `git apply --reject` and fix hunks; or re-generate diffs from a working tree |

---

## Regenerating patches (maintainers)

Against a clean Lineage tree that already has the feature applied as working-tree edits:

```bash
# Example for frameworks/base (include new files with git add -N or git add)
cd $ANDROID_BUILD_TOP/frameworks/base
git diff > /tmp/0001.patch
# Repeat per repo; keep the four-file layout and re-test:
./install_fake_location.sh --check $ANDROID_BUILD_TOP
```

Current patches were produced from:

| Repo | Role |
|------|------|
| `frameworks/base` | LOS 23.2 alioth tree |
| `packages/services/Telephony` | same |
| `packages/modules/Wifi` | same |
| `packages/modules/Connectivity` | same |

---

## License

Patch content follows the Apache 2.0 headers of the touched AOSP / LineageOS files. Use at your own risk; intended for personal / educational builds.
