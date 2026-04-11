# FakeLocation v3 — LineageOS 23.2 System-Level GPS Spoofing

A complete system-level fake location subsystem for **LineageOS 23.2 (Android 14)** on Pixel 9 Pro XL (komodo). Intercepts every location data path at the framework level — no root app, no mock location permission, no per-app configuration required.

> **Tested on:** LineageOS 23.2 / Android 14 / Pixel 9 Pro XL (komodo)  
> **Activation key:** `Settings.Global["fake_location_coords"]`

---

## Features

- Stable fake GPS coordinates delivered to **all apps** including Baidu Maps
- Blocks all real-location bypass paths: GPS HAL, cell towers, Wi-Fi scanning, GNSS measurements, NMEA
- Quick Settings tile for phone-only control (no computer needed)
- Realistic jitter (±2–5 m) and slow drift to simulate natural movement
- Zero residual — real coordinates never reach user space when active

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
        ├─► WifiServiceImpl.getScanResults()                  [suppress]
        └─► PhoneInterfaceManager (getAllCellInfo etc.)        [suppress]
```

---

## Modified Files

### Repository: `frameworks/base`

| File | Type | Change |
|------|------|--------|
| `services/core/java/com/android/server/location/FakeLocationManager.java` | **NEW** | Core singleton: Settings.Global reader, ContentObserver, Location generator, NMEA generator, jitter/drift logic |
| `services/core/java/com/android/server/location/LocationManagerService.java` | Modified | `getLastLocation()` returns fake location when active |
| `services/core/java/com/android/server/location/provider/LocationProviderManager.java` | Modified | `onReportLocation()` replaces all provider results (gps/network/passive) |
| `services/core/java/com/android/server/location/gnss/GnssLocationProvider.java` | Modified | (1) `handleReportLocation()` replaces GPS fix at HAL boundary; (2) `onSetRequest()` starts/stops periodic fake injection loop; (3) `mFakeLocationRunnable` Runnable field |
| `services/core/java/com/android/server/location/gnss/GnssMeasurementsProvider.java` | Modified | Suppresses raw GNSS measurement callbacks; uses `FakeLocationManager.isFakeActive()` static helper (fixes null-Context bug in system_server) |
| `services/core/java/com/android/server/location/gnss/GnssNavigationMessageProvider.java` | Modified | Same as above for navigation message callbacks |
| `services/core/java/com/android/server/location/gnss/GnssManagerService.java` | Modified | Replaces NMEA sentences with synthetic `$GPGGA`/`$GPRMC` from FakeLocationManager |
| `services/core/java/com/android/server/ConnectivityService.java` | Modified | Redacts `WifiInfo` fields (BSSID, SSID, MAC) in `NetworkCapabilities` |
| `packages/SystemUI/src/com/android/systemui/qs/tiles/FakeLocationTile.java` | **NEW** | Quick Settings tile: tap to toggle, long-press to edit coordinates |
| `packages/SystemUI/src/com/android/systemui/lineage/LineageModule.kt` | Modified | Dagger DI bindings and `QSTileConfig` for `FakeLocationTile` |
| `packages/SystemUI/res/drawable/ic_fake_location.xml` | **NEW** | Vector icon for the QS tile |
| `packages/SystemUI/res/values/strings.xml` | Modified | Chinese UI strings for tile label, dialog, error messages |
| `packages/SystemUI/res/values/config.xml` | Modified | Adds `fake_location` to `quick_settings_tiles_stock` list |

### Repository: `packages/services/Telephony`

| File | Type | Change |
|------|------|--------|
| `src/com/android/phone/PhoneInterfaceManager.java` | Modified | Suppresses `getAllCellInfo()`, `getCachedCellInfo()`, `requestCellInfoUpdateInternal()` — **root cause fix**: Baidu uploads cell tower fingerprints to Baidu Cloud Positioning achieving <50 m accuracy without GPS |

### Repository: `packages/modules/Wifi`

| File | Type | Change |
|------|------|--------|
| `service/java/com/android/server/wifi/WifiServiceImpl.java` | Modified | Suppresses Wi-Fi scan results returned to apps |

### Repository: `packages/modules/Connectivity`

| File | Type | Change |
|------|------|--------|
| `service/src/com/android/server/ConnectivityService.java` | Modified | Redacts `WifiInfo` fields (BSSID, SSID, MAC) in `NetworkCapabilities` when fake is active |

---

## Patches

Four patch files are provided, one per git repository:

```
0001-frameworks-base-FakeLocation-v3.patch     # frameworks/base
0002-Telephony-FakeLocation-v3.patch           # packages/services/Telephony
0003-Wifi-FakeLocation-v3.patch                # packages/modules/Wifi
0004-Connectivity-FakeLocation-v3.patch        # packages/modules/Connectivity
```

---

## Applying to a New Source Tree

### Prerequisites

- LineageOS 23.2 source synced for `komodo` (Pixel 9 Pro XL)
- Android build environment set up (`envsetup.sh`, `breakfast komodo`)
- The three `.patch` files from this repository

### Step 1 — Apply patches

```bash
cd $ANDROID_BUILD_TOP

# frameworks/base
cd frameworks/base
git apply /path/to/0001-frameworks-base-FakeLocation-v3.patch
cd $ANDROID_BUILD_TOP

# Telephony
cd packages/services/Telephony
git apply /path/to/0002-Telephony-FakeLocation-v3.patch
cd $ANDROID_BUILD_TOP

# Wifi
cd packages/modules/Wifi
git apply /path/to/0003-Wifi-FakeLocation-v3.patch
cd $ANDROID_BUILD_TOP

# Connectivity
cd packages/modules/Connectivity
git apply /path/to/0004-Connectivity-FakeLocation-v3.patch
cd $ANDROID_BUILD_TOP
```

If `git apply` rejects due to context mismatch (different LineageOS revision), try:
```bash
git apply --reject --whitespace=fix /path/to/patch
# Then manually resolve any .rej files
```

### Step 2 — Build

```bash
source build/envsetup.sh
breakfast komodo

# Option A: incremental (faster, for patch-only updates)
mka services          # rebuilds services.jar
mka SystemUI          # rebuilds SystemUI.apk
mka TeleService       # rebuilds TeleService.apk (Telephony)

# Option B: full ROM
mka bacon
```

### Step 3 — Flash (incremental, no full OTA needed)

```bash
adb root
adb remount

# Push services.jar
adb push out/target/product/komodo/system/framework/services.jar /system/framework/services.jar
adb shell rm -f /system/framework/oat/arm64/services.{odex,vdex,art}

# Push SystemUI
adb push out/target/product/komodo/system_ext/priv-app/SystemUI/SystemUI.apk /system_ext/priv-app/SystemUI/SystemUI.apk
adb shell rm -f /system_ext/priv-app/SystemUI/oat/arm64/SystemUI.{odex,vdex}

# Push TeleService (if Telephony was changed)
adb push out/target/product/komodo/system_priv-app/TeleService/TeleService.apk /system/priv-app/TeleService/TeleService.apk

adb reboot
```

---

## Usage

### With Quick Settings tile (phone-only, no computer)

1. Pull down twice → tap **Edit** (pencil icon)
2. Find **"伪造位置"** tile → drag to panel → save
3. **Tap tile** (inactive) → enter coordinates → OK → fake location active
4. **Tap tile** (active) → immediately deactivates
5. **Long-press tile** → edit coordinates without deactivating

> Coordinate format: `latitude,longitude` e.g. `39.9042,116.4074` (Tiananmen Square, Beijing)

### Via ADB

```bash
# Activate
adb shell settings put global fake_location_coords "39.9042,116.4074"

# Deactivate
adb shell settings delete global fake_location_coords
```

### Prerequisites

- **Location / GPS must be ON** in device settings. Baidu Maps refuses to run without it. The framework intercepts all real data regardless.

---

## Key Design Decisions

### Why `Settings.Global` instead of a file?

v1/v2 used `/data/local/tmp/fake_location.txt`. `Settings.Global` provides:
- Proper `ContentObserver` cache invalidation (instant toggle)
- No file permission management
- Accessible from QS tile without `WRITE_EXTERNAL_STORAGE`

### Why the `isFakeActive()` static helper?

`GnssMeasurementsProvider` and `GnssNavigationMessageProvider` run inside `system_server`. `ActivityThread.currentApplication()` returns `null` in that context, so the original pattern `if (ctx != null && FakeLocationManager.getInstance(ctx).isFakeLocationActive())` never executed. The static helper accesses the already-initialized singleton directly:

```java
public static boolean isFakeActive() {
    FakeLocationManager inst = sInstance;
    return inst != null && inst.isFakeLocationActive();
}
```

### Why patch `PhoneInterfaceManager` (cell towers)?

Baidu Maps does **not** require GPS lock to achieve high accuracy. Even with GPS spoofed, it uploads real cell tower scan results to Baidu's cloud positioning service (LBS), which achieves <50 m accuracy from cell fingerprints alone — **even without a SIM card**, because the device scans nearby towers passively. Suppressing `getAllCellInfo()` / `getCachedCellInfo()` / `requestCellInfoUpdateInternal()` closes this bypass completely.

### Why the `mFakeLocationRunnable` injection loop?

`GnssLocationProvider.handleReportLocation()` only fires when the GPS HAL delivers a real fix — which never happens indoors without satellite signal. Without the injection loop, `requestLocationUpdates()` listeners (like Baidu) receive zero callbacks and show "定位失败". The loop calls `reportLocation()` every `max(requestedInterval, 1000)` ms, exactly mimicking a real GPS fix delivery.

---

## Bypass Paths — Full Inventory

| Path | Blocked by | Notes |
|------|-----------|-------|
| `LocationManager.getLastLocation()` | `LocationManagerService` patch | First location returned |
| `LocationManager.requestLocationUpdates()` | `LocationProviderManager` + injection loop | Continuous updates |
| GPS HAL fix | `GnssLocationProvider.handleReportLocation()` | Replaced at HAL boundary |
| GPS active injection | `GnssLocationProvider.onSetRequest()` + Runnable | Fires even without satellite signal |
| NMEA sentences | `GnssManagerService` patch | `$GPGGA`/`$GPRMC` replaced |
| Raw GNSS measurements | `GnssMeasurementsProvider` patch | Carrier phase, pseudorange etc. |
| GNSS navigation messages | `GnssNavigationMessageProvider` patch | Ephemeris data |
| Cell tower scan | `PhoneInterfaceManager` patch | **Root cause** for Baidu cloud LBS |
| Wi-Fi AP scan | `WifiServiceImpl` patch | BSSID/signal fingerprints |
| Wi-Fi BSSID in network caps | `ConnectivityService` patch | WifiInfo inside NetworkCapabilities |

---

## Troubleshooting

**Tile not visible in QS editor**  
→ `quick_settings_tiles_stock` in `SystemUI/res/values/config.xml` must include `fake_location`. Rebuild + push SystemUI.

**"定位失败" in Baidu Maps**  
→ GPS switch is OFF. Turn on Location in device settings.

**Baidu shows real location**  
→ Check logcat: `adb logcat -s FakeLocation:D`. If no `fake loop started` log, `onSetRequest` patch didn't apply. If no `suppressing getAllCellInfo`, Telephony patch didn't apply.

**`GnssMeasurements` not suppressed (logcat shows real measurements)**  
→ Verify `GnssMeasurementsProvider` uses `FakeLocationManager.isFakeActive()` (static), not `getInstance(ctx)` with a potentially-null Context.

**`git apply` fails with "does not exist in index"**  
→ The patch was generated against a specific commit. Use `git apply --reject` and manually apply the `.rej` hunks, or cherry-pick the relevant code blocks by hand using the documentation above.
