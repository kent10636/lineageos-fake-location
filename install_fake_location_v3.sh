#!/bin/bash
#
# install_fake_location_v3.sh
# Applies FakeLocation v3 patch to LineageOS 23.2 source tree.
#
# Changes vs v2:
#   - Trigger: Settings.Global "fake_location_coords" (replaces /data/local/tmp file)
#     - No SELinux issues, persists across reboots, reacts in < 100ms
#   - NEW: GNSS NMEA interception (GnssNmeaProvider / GnssManagerService)
#   - NEW: GnssMeasurements + GnssNavigationMessage suppression
#   - NEW: ConnectivityService WifiInfo BSSID/SSID redaction
#   - NEW: SystemUI Quick Settings tile (FakeLocationTile)
#     - On-device coordinate entry dialog, no ADB needed
#
# Usage: ./install_fake_location_v3.sh [LINEAGE_ROOT]
#
# After install, build:
#   source build/envsetup.sh
#   lunch lineage_komodo-bp4a-userdebug
#   mka bacon
#

set -e

LINEAGE_ROOT="${1:-$HOME/android/lineage}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SETTINGS_KEY="fake_location_coords"
SETTINGS_CHECK='(android.provider.Settings.Global.getString(mContext.getContentResolver(), "fake_location_coords") != null && !android.provider.Settings.Global.getString(mContext.getContentResolver(), "fake_location_coords").isEmpty())'

echo "=== FakeLocation Patch v3 Installer ==="
echo "Target: $LINEAGE_ROOT"
echo ""

if [ ! -d "$LINEAGE_ROOT/frameworks/base" ]; then
    echo "ERROR: Not an AOSP/LineageOS source tree: $LINEAGE_ROOT"
    exit 1
fi

# ============================================================
# 1. FakeLocationManager.java — core singleton
# ============================================================
echo "[1/9] Installing FakeLocationManager.java"
DEST="$LINEAGE_ROOT/frameworks/base/services/core/java/com/android/server/location"
cp "$SCRIPT_DIR/FakeLocationManager.java" "$DEST/FakeLocationManager.java"
echo "  -> $DEST/FakeLocationManager.java"

# ============================================================
# 2. LocationManagerService.java — getLastLocation interception
# ============================================================
echo "[2/9] Patching LocationManagerService.java"
LMS="$LINEAGE_ROOT/frameworks/base/services/core/java/com/android/server/location/LocationManagerService.java"

if ! grep -q "FakeLocation" "$LMS"; then
    python3 - <<PYEOF
import re, sys

path = "$LMS"
with open(path) as f:
    content = f.read()

# Add import
if 'import com.android.server.location.FakeLocationManager' not in content:
    content = content.replace(
        'package com.android.server.location;',
        'package com.android.server.location;\n\nimport com.android.server.location.FakeLocationManager;'
    )

# Inject before first return in getLastLocation
inject = '''        // >>> FakeLocation v3
        FakeLocationManager fakeMgr = FakeLocationManager.getInstance(mContext);
        if (fakeMgr.isFakeLocationActive()) {
            Location fakeLocation = fakeMgr.createFakeLocation(provider);
            if (fakeLocation != null) return fakeLocation;
        }
        // <<< FakeLocation v3
'''
# Insert before the real return inside getLastLocation — find the method body
content = re.sub(
    r'(public Location getLastLocation\b[^{]*\{)',
    r'\1\n' + inject,
    content, count=1
)

with open(path, 'w') as f:
    f.write(content)
print("  -> getLastLocation patched")
PYEOF
else
    echo "  -> Already patched, skipping"
fi

# ============================================================
# 3. LocationProviderManager.java — onReportLocation interception
# ============================================================
echo "[3/9] Patching LocationProviderManager.java"
LPM="$LINEAGE_ROOT/frameworks/base/services/core/java/com/android/server/location/provider/LocationProviderManager.java"

if ! grep -q "FakeLocation" "$LPM"; then
    python3 - <<PYEOF
path = "$LPM"
with open(path) as f:
    content = f.read()

if 'import com.android.server.location.FakeLocationManager' not in content:
    content = content.replace(
        'package com.android.server.location.provider;',
        'package com.android.server.location.provider;\n\nimport com.android.server.location.FakeLocationManager;'
    )

inject = '''
        // >>> FakeLocation v3: intercept ALL location reports
        FakeLocationManager __flm = FakeLocationManager.getInstance(mContext);
        if (__flm.isFakeLocationActive()) {
            java.util.ArrayList<android.location.Location> __faked = new java.util.ArrayList<>();
            for (int __i = 0; __i < locationResult.size(); __i++) {
                __faked.add(__flm.applyFakeLocation(locationResult.get(__i)));
            }
            try { locationResult = LocationResult.wrap(__faked).validate(); }
            catch (Exception __e) { /* keep original */ }
        }
        // <<< FakeLocation v3
'''

content = content.replace(
    'LocationResult processed;',
    'LocationResult processed;' + inject,
    1
)

with open(path, 'w') as f:
    f.write(content)
print("  -> onReportLocation patched")
PYEOF
else
    echo "  -> Already patched, skipping"
fi

# ============================================================
# 4. GnssNmeaProvider.java (or GnssManagerService.java)
#    Replace real NMEA with fake sentences
# ============================================================
echo "[4/9] Patching GNSS NMEA provider"
GNSS_DIR="$LINEAGE_ROOT/frameworks/base/services/core/java/com/android/server/location/gnss"

# Try GnssNmeaProvider first, fall back to GnssManagerService
NMEA_FILE=""
for f in "$GNSS_DIR/GnssNmeaProvider.java" "$GNSS_DIR/GnssManagerService.java"; do
    if [ -f "$f" ]; then NMEA_FILE="$f"; break; fi
done

if [ -z "$NMEA_FILE" ]; then
    echo "  -> WARNING: GNSS NMEA file not found, skipping"
else
    if ! grep -q "FakeLocation" "$NMEA_FILE"; then
        python3 - <<PYEOF
import re
path = "$NMEA_FILE"
with open(path) as f:
    content = f.read()

# Add import
pkg_line = [l for l in content.split('\n') if l.startswith('package ')][0]
if 'import com.android.server.location.FakeLocationManager' not in content:
    content = content.replace(pkg_line, pkg_line + '\n\nimport com.android.server.location.FakeLocationManager;')

# Find deliverToListeners / onNmeaReceived call and wrap it
inject_before = '''
            // >>> FakeLocation v3: replace NMEA
            FakeLocationManager __flm = FakeLocationManager.getInstance(
                android.app.ActivityThread.currentApplication());
            if (__flm.isFakeLocationActive()) {
                String[] __fakeNmea = __flm.createFakeNmeaSentences();
                if (__fakeNmea != null) {
                    final long __ts = timestamp;
                    for (String __s : __fakeNmea) {
                        deliverToListeners(l -> l.onNmeaReceived(__ts, __s));
                    }
                    return;
                }
            }
            // <<< FakeLocation v3
'''

# Pattern: look for the deliverToListeners call in onReportNmea
content = re.sub(
    r'(void onReportNmea[^{]*\{)',
    r'\1' + inject_before,
    content, count=1
)

with open(path, 'w') as f:
    f.write(content)
print("  -> GNSS NMEA patched: " + path.split("/")[-1])
PYEOF
    else
        echo "  -> Already patched, skipping"
    fi
fi

# ============================================================
# 5. GnssMeasurementsProvider.java — suppress raw measurements
# ============================================================
echo "[5/9] Patching GnssMeasurementsProvider.java"
MEAS="$GNSS_DIR/GnssMeasurementsProvider.java"

if [ -f "$MEAS" ] && ! grep -q "FakeLocation" "$MEAS"; then
    python3 - <<PYEOF
import re
path = "$MEAS"
with open(path) as f:
    content = f.read()

pkg_line = [l for l in content.split('\n') if l.startswith('package ')][0]
if 'import com.android.server.location.FakeLocationManager' not in content:
    content = content.replace(pkg_line, pkg_line + '\n\nimport com.android.server.location.FakeLocationManager;')

inject = '''
        // >>> FakeLocation v3: suppress raw measurements
        if (FakeLocationManager.getInstance(
                android.app.ActivityThread.currentApplication()).isFakeLocationActive()) {
            android.util.Log.d("FakeLocation", "GnssMeasurements suppressed");
            return;
        }
        // <<< FakeLocation v3
'''

content = re.sub(
    r'(void onReportMeasurements[^{]*\{)',
    r'\1' + inject,
    content, count=1
)

with open(path, 'w') as f:
    f.write(content)
print("  -> GnssMeasurementsProvider patched")
PYEOF
else
    echo "  -> Already patched or not found, skipping"
fi

# ============================================================
# 6. GnssNavigationMessageProvider.java — suppress nav messages
# ============================================================
echo "[6/9] Patching GnssNavigationMessageProvider.java"
NAVMSG="$GNSS_DIR/GnssNavigationMessageProvider.java"

if [ -f "$NAVMSG" ] && ! grep -q "FakeLocation" "$NAVMSG"; then
    python3 - <<PYEOF
import re
path = "$NAVMSG"
with open(path) as f:
    content = f.read()

pkg_line = [l for l in content.split('\n') if l.startswith('package ')][0]
if 'import com.android.server.location.FakeLocationManager' not in content:
    content = content.replace(pkg_line, pkg_line + '\n\nimport com.android.server.location.FakeLocationManager;')

inject = '''
        // >>> FakeLocation v3: suppress nav messages
        if (FakeLocationManager.getInstance(
                android.app.ActivityThread.currentApplication()).isFakeLocationActive()) {
            android.util.Log.d("FakeLocation", "GnssNavigationMessage suppressed");
            return;
        }
        // <<< FakeLocation v3
'''

content = re.sub(
    r'(void onReportNavigationMessage[^{]*\{)',
    r'\1' + inject,
    content, count=1
)

with open(path, 'w') as f:
    f.write(content)
print("  -> GnssNavigationMessageProvider patched")
PYEOF
else
    echo "  -> Already patched or not found, skipping"
fi

# ============================================================
# 7. ConnectivityService.java — sanitize WifiInfo in NC delivery
# ============================================================
echo "[7/9] Patching ConnectivityService.java"
CS="$LINEAGE_ROOT/frameworks/base/services/core/java/com/android/server/ConnectivityService.java"

if ! grep -q "FakeLocation" "$CS"; then
    python3 - <<PYEOF
import re
path = "$CS"
with open(path) as f:
    content = f.read()

inject = '''
            // >>> FakeLocation v3: sanitize WifiInfo BSSID/SSID
            if (newNc != null) {
                String __flCoords = android.provider.Settings.Global.getString(
                    mContext.getContentResolver(), "fake_location_coords");
                if (__flCoords != null && !__flCoords.isEmpty()) {
                    android.net.TransportInfo __ti = newNc.getTransportInfo();
                    if (__ti instanceof android.net.wifi.WifiInfo) {
                        android.net.wifi.WifiInfo __san =
                            ((android.net.wifi.WifiInfo) __ti).makeCopy(
                                android.net.NetworkCapabilities.REDACT_FOR_ACCESS_FINE_LOCATION
                                | android.net.NetworkCapabilities.REDACT_FOR_LOCAL_MAC_ADDRESS);
                        newNc = new android.net.NetworkCapabilities.Builder(newNc)
                            .setTransportInfo(__san).build();
                        android.util.Log.d("FakeLocation", "ConnectivityService: WifiInfo sanitized");
                    }
                }
            }
            // <<< FakeLocation v3
'''

# Insert before the return in createWithSensitiveInfoSanitizedIfNecessaryWhenParceled
content = re.sub(
    r'(NetworkCapabilities createWithSensitiveInfoSanitizedIfNecessaryWhenParceled[^{]*\{)',
    r'\1' + inject,
    content, count=1
)

with open(path, 'w') as f:
    f.write(content)
print("  -> ConnectivityService patched")
PYEOF
else
    echo "  -> Already patched, skipping"
fi

# ============================================================
# 8. WifiServiceImpl.java — suppress scan results
# ============================================================
echo "[8/9] Patching WifiServiceImpl.java"
WIFI="$LINEAGE_ROOT/packages/modules/Wifi/service/java/com/android/server/wifi/WifiServiceImpl.java"

if ! grep -q "fake_location_coords" "$WIFI"; then
    python3 - <<PYEOF
path = "$WIFI"
with open(path) as f:
    content = f.read()

check = '(android.provider.Settings.Global.getString(mContext.getContentResolver(), "fake_location_coords") != null && !android.provider.Settings.Global.getString(mContext.getContentResolver(), "fake_location_coords").isEmpty())'

# getScanResults: empty the list before returning
inject = '''
        // >>> FakeLocation v3: suppress WiFi scan results
        if (%s) {
            android.util.Log.d("FakeLocation", "WiFi getScanResults suppressed");
            scanResults.clear();
        }
        // <<< FakeLocation v3
''' % check

content = content.replace(
    'return new ParceledListSlice<>(scanResults);',
    inject + 'return new ParceledListSlice<>(scanResults);',
    1
)

# startScan: return false so callers see "scan unavailable" rather than
# "scan succeeded but 0 results" — the latter trips Baidu LBS SDK's
# anomaly detection and causes it to reject the GPS fix entirely.
inject2 = '''
        // >>> FakeLocation v3: suppress WiFi startScan (return false, not true)
        if (%s) {
            android.util.Log.d("FakeLocation", "WiFi startScan suppressed (return false)");
            return false;
        }
        // <<< FakeLocation v3
''' % check

content = content.replace(
    'public boolean startScan(String packageName, String featureId) {',
    'public boolean startScan(String packageName, String featureId) {' + inject2,
    1
)

with open(path, 'w') as f:
    f.write(content)
print("  -> WifiServiceImpl patched")
PYEOF
else
    echo "  -> Already patched, skipping"
fi

# ============================================================
# 9. SystemUI — FakeLocationTile.java + resources
# ============================================================
echo "[9/9] Installing SystemUI FakeLocationTile"

SUI="$LINEAGE_ROOT/packages/apps/SystemUI"
# Check alternate path (LineageOS sometimes has SystemUI under frameworks/base/packages)
[ -d "$LINEAGE_ROOT/frameworks/base/packages/SystemUI" ] && \
    SUI="$LINEAGE_ROOT/frameworks/base/packages/SystemUI"

TILES_DIR="$SUI/src/com/android/systemui/qs/tiles"
DRAWABLE_DIR="$SUI/res/drawable"
STRINGS_FILE="$SUI/res/values/strings.xml"

# FakeLocationTile.java
cp "$SCRIPT_DIR/FakeLocationTile.java" "$TILES_DIR/FakeLocationTile.java"
echo "  -> FakeLocationTile.java installed"

# ic_fake_location.xml
cp "$SCRIPT_DIR/ic_fake_location.xml" "$DRAWABLE_DIR/ic_fake_location.xml"
echo "  -> ic_fake_location.xml installed"

# String resources
if ! grep -q "fake_location_label" "$STRINGS_FILE"; then
    python3 - <<PYEOF
path = "$STRINGS_FILE"
with open(path) as f:
    content = f.read()

insert = """
    <!-- FakeLocation QS Tile -->
    <string name="quick_settings_fake_location_label">伪造位置</string>
    <string name="quick_settings_fake_location_off">点击设置</string>
    <string name="fake_location_dialog_title">设置伪造位置</string>
    <string name="fake_location_input_hint">纬度, 经度（例：39.9042, 116.4074）</string>
    <string name="fake_location_error_empty">请输入经纬度</string>
    <string name="fake_location_error_format">格式错误，请输入：纬度,经度</string>
    <string name="fake_location_error_number">请输入有效数字</string>
    <string name="fake_location_error_lat">纬度范围：-90 ~ 90</string>
    <string name="fake_location_error_lng">经度范围：-180 ~ 180</string>
"""

content = content.replace('</resources>', insert + '</resources>')
with open(path, 'w') as f:
    f.write(content)
print("  -> String resources added")
PYEOF
else
    echo "  -> String resources already present, skipping"
fi

# Dagger registration — find the tile module
echo "  -> Registering tile in Dagger module..."
python3 - <<PYEOF
import subprocess, sys, os

lineage_root = "$LINEAGE_ROOT"
sui = "$SUI"

# Find Dagger tile module
result = subprocess.run(
    ['grep', '-rn', 'CaffeineTile', os.path.join(sui, 'src'), '--include=*.java', '--include=*.kt', '-l'],
    capture_output=True, text=True
)
files = result.stdout.strip().split('\n')
module_file = next((f for f in files if 'Module' in f or 'module' in f.lower()), files[0] if files else None)

if not module_file or not os.path.exists(module_file):
    print("  WARNING: Could not auto-find Dagger module. Manual registration required.")
    print("  Run: grep -rn 'CaffeineTile' " + sui + "/src --include='*.java' --include='*.kt' -l")
    sys.exit(0)

with open(module_file) as f:
    content = f.read()

if 'FakeLocationTile' in content:
    print("  -> Already registered in " + module_file)
    sys.exit(0)

# Kotlin module
if module_file.endswith('.kt'):
    # Add import
    if 'import com.android.systemui.qs.tiles.FakeLocationTile' not in content:
        last_import = content.rfind('\nimport ')
        end = content.find('\n', last_import + 1)
        content = content[:end] + '\nimport com.android.systemui.qs.tiles.FakeLocationTile' + content[end:]

    # Add binding after CaffeineTile binding
    caffeine_bind = [l for l in content.split('\n') if 'CaffeineTile' in l and ('Binds' in l or 'bind' in l.lower())]
    if caffeine_bind:
        ref = caffeine_bind[0]
        # Derive fake binding from caffeine binding
        fake_bind = ref.replace('CaffeineTile', 'FakeLocationTile').replace('caffeine', 'fake_location').replace('Caffeine', 'FakeLocation')
        content = content.replace(ref, ref + '\n' + fake_bind, 1)

# Java module
else:
    if 'import com.android.systemui.qs.tiles.FakeLocationTile' not in content:
        content = content.replace(
            'import com.android.systemui.qs.tiles.CaffeineTile;',
            'import com.android.systemui.qs.tiles.CaffeineTile;\nimport com.android.systemui.qs.tiles.FakeLocationTile;'
        )
    caffeine_lines = [l for l in content.split('\n') if 'CaffeineTile' in l and 'abstract' in l]
    if caffeine_lines:
        ref = caffeine_lines[0]
        fake = ref.replace('CaffeineTile', 'FakeLocationTile').replace('caffeine', 'fake_location').replace('Caffeine', 'FakeLocation')
        content = content.replace(ref, ref + '\n' + fake, 1)

with open(module_file, 'w') as f:
    f.write(content)
print("  -> Registered in " + module_file)
PYEOF

echo ""
echo "=== Patch v3 Complete ==="
echo ""
echo "Modified files:"
echo "  NEW  frameworks/base/.../location/FakeLocationManager.java"
echo "  MOD  frameworks/base/.../location/LocationManagerService.java"
echo "  MOD  frameworks/base/.../location/provider/LocationProviderManager.java"
echo "  MOD  frameworks/base/.../location/gnss/GnssNmeaProvider.java  (or GnssManagerService)"
echo "  MOD  frameworks/base/.../location/gnss/GnssMeasurementsProvider.java"
echo "  MOD  frameworks/base/.../location/gnss/GnssNavigationMessageProvider.java"
echo "  MOD  frameworks/base/services/core/.../ConnectivityService.java"
echo "  MOD  packages/modules/Wifi/.../WifiServiceImpl.java"
echo "  NEW  SystemUI/src/.../qs/tiles/FakeLocationTile.java"
echo "  NEW  SystemUI/res/drawable/ic_fake_location.xml"
echo "  MOD  SystemUI/res/values/strings.xml"
echo "  MOD  SystemUI/.../LineageModule.kt (or QSTilesModule)"
echo ""
echo "Build:"
echo "  source build/envsetup.sh"
echo "  lunch lineage_komodo-bp4a-userdebug"
echo "  mka bacon"
echo ""
echo "Activate via ADB (debug):"
echo "  adb shell settings put global fake_location_coords \"39.9042,116.4074\""
echo "  adb shell settings delete global fake_location_coords  # deactivate"
echo ""
echo "Or activate on-device via Quick Settings tile."
