# CLAUDE.md

Guidance for AI assistants and humans working in this repository.

## Repository nature

This is **not a buildable Android project**. It is a **patch distribution** for LineageOS **23.2 (Android 16, SDK 36)** on **Redmi K40 (`alioth`)**.

It ships:

- Four `git apply` patches (`0001`–`0004`) for:
  - `frameworks/base`
  - `packages/services/Telephony`
  - `packages/modules/Wifi`
  - `packages/modules/Connectivity`
- `install_fake_location.sh` — apply / `--check` / `--reverse` for all four patches
- Reference copies: `FakeLocationManager.java`, `FakeLocationTile.java`, `ic_fake_location.xml` (must stay in sync with `0001`)
- Docs: `README.md`, `README.zh.md`

No Gradle, no unit tests, no CI. Validation is on-device (logcat + target apps).

**Do not** resurrect the old regex-based installer that edited files with inline Python. That approach was incomplete (missed Telephony / GNSS inject loop, wrong Connectivity path, null-Context bug) and has been replaced by clean patches + the shell applier.

## Target platform (current)

| Item | Value |
|------|--------|
| OS | LineageOS 23.2 |
| Android | 16 (API 36) |
| Device | Redmi K40 / `alioth` (also POCO F3, Mi 11X) |
| Default source root | `~/android/lineage` |
| Product out | `out/target/product/alioth/` |

Framework patches are **device-agnostic**. Only breakfast/lunch product paths are device-specific. Historical `komodo` (Pixel 9 Pro XL) references are obsolete for apply/build/flash instructions.

## Apply, build, flash

```bash
# Preferred
./install_fake_location.sh /path/to/lineage
./install_fake_location.sh --check /path/to/lineage
./install_fake_location.sh --reverse /path/to/lineage

# Manual
cd $ANDROID_BUILD_TOP/frameworks/base && git apply .../0001-....patch
cd $ANDROID_BUILD_TOP/packages/services/Telephony && git apply .../0002-....patch
cd $ANDROID_BUILD_TOP/packages/modules/Wifi && git apply .../0003-....patch
cd $ANDROID_BUILD_TOP/packages/modules/Connectivity && git apply .../0004-....patch

# Build — full ROM recommended (Wifi + Connectivity are APEX)
source build/envsetup.sh && breakfast alioth && mka bacon

# Incremental only updates services / SystemUI / TeleService — not APEX modules
mka services SystemUI TeleService
```

Runtime:

```bash
adb shell settings put global fake_location_coords "39.9042,116.4074"
adb shell settings delete global fake_location_coords
adb logcat -s FakeLocation:D FakeLocationManager:D
```

## Architecture (what the patches do)

Activation: `Settings.Global["fake_location_coords"] = "lat,lng"`.

`FakeLocationManager` in `system_server` caches coords with a ContentObserver. On activate/deactivate it also saves and clears `wifi_scan_always_enabled` / `ble_scan_always_enabled`.

Interception points (all guarded by the same settings key or `FakeLocationManager`):

- `LocationManagerService.getLastLocation`
- `LocationProviderManager.onReportLocation`
- `GnssLocationProvider` — replace HAL fixes + `mFakeLocationRunnable` inject loop (required indoors)
- `GnssNmeaProvider` — synthetic `$GPGGA` / `$GPRMC`
- `GnssMeasurementsProvider` / `GnssNavigationMessageProvider` — early return via **`FakeLocationManager.isFakeActive()`** (static; do not use null Application context)
- `PhoneInterfaceManager` — cell location / cell info APIs
- `WifiServiceImpl` — empty `getScanResults`, `startScan` returns false
- `ConnectivityService` (modules tree, **not** `frameworks/base`) — redact WifiInfo on NetworkCapabilities

Fence comments: `// >>> FakeLocation` … `// <<< FakeLocation`. Grep `FakeLocation` to audit application.

## Conventions

- Prefer updating **patches** over one-off edits in the Lineage tree without regenerating diffs.
- Keep Chinese user-visible QS strings.
- Never mark locations with `mockProvider`.
- System Location toggle must remain ON for many apps; do not “fix” that by turning GPS off in docs.
- After regenerating patches, always run `./install_fake_location.sh --check` on a clean tree, then apply/reverse once.

## Regenerating patches

1. Start from a clean Lineage tree matching 23.2 / alioth.
2. Apply current patches or re-introduce the feature.
3. For each of the four git projects, produce a unified diff (include new files).
4. Replace `0001`–`0004` in this repo; refresh reference Java/XML from `frameworks/base`.
5. `./install_fake_location.sh --check && apply && --reverse` must all succeed with a clean tree afterward.

## Common pitfalls

| Pitfall | Correct approach |
|---------|------------------|
| Editing only the reference `.java` in this repo | Apply patches to the Lineage tree |
| Pushing only `services.jar` and expecting Wi-Fi suppression | Flash full ROM or rebuild Wifi/Connectivity APEX |
| Using `ActivityThread.currentApplication()` in GNSS suppress paths | Use `FakeLocationManager.isFakeActive()` |
| Patching `frameworks/base/.../ConnectivityService.java` | File lives under `packages/modules/Connectivity` on this tree |
| Docs saying Android 14 / komodo for apply paths | Use Android 16 / alioth |
