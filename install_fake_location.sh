#!/bin/bash
#
# install_fake_location.sh
#
# Apply FakeLocation patches to a LineageOS 23.2 (Android 16) source tree.
# Generated and verified against Redmi K40 (alioth). Framework changes are
# device-independent; only build/flash product paths are device-specific.
#
# Usage:
#   ./install_fake_location.sh [LINEAGE_ROOT]
#   ./install_fake_location.sh --check [LINEAGE_ROOT]   # dry-run only
#   ./install_fake_location.sh --reverse [LINEAGE_ROOT] # remove patches
#
# Default LINEAGE_ROOT: $HOME/android/lineage
#
# After a successful apply:
#   cd $LINEAGE_ROOT
#   source build/envsetup.sh
#   breakfast alioth
#   mka bacon          # full ROM (recommended: Wifi/Connectivity are APEX)
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
MODE="apply"
LINEAGE_ROOT="${HOME}/android/lineage"
DEVICE="${FAKE_LOCATION_DEVICE:-alioth}"

usage() {
    sed -n '2,22p' "$0" | sed 's/^# \?//'
    exit "${1:-0}"
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -h|--help) usage 0 ;;
        --check)   MODE="check"; shift ;;
        --reverse) MODE="reverse"; shift ;;
        --device)  DEVICE="$2"; shift 2 ;;
        -*)
            echo "Unknown option: $1" >&2
            usage 1
            ;;
        *)
            LINEAGE_ROOT="$1"
            shift
            ;;
    esac
done

LINEAGE_ROOT="$(cd "$LINEAGE_ROOT" && pwd)"

declare -A PATCH_REPOS=(
    ["0001-frameworks-base-FakeLocation.patch"]="frameworks/base"
    ["0002-Telephony-FakeLocation.patch"]="packages/services/Telephony"
    ["0003-Wifi-FakeLocation.patch"]="packages/modules/Wifi"
    ["0004-Connectivity-FakeLocation.patch"]="packages/modules/Connectivity"
)

# Ordered application list
PATCHES=(
    "0001-frameworks-base-FakeLocation.patch"
    "0002-Telephony-FakeLocation.patch"
    "0003-Wifi-FakeLocation.patch"
    "0004-Connectivity-FakeLocation.patch"
)

echo "=== FakeLocation installer ==="
echo "Mode:         $MODE"
echo "Lineage root: $LINEAGE_ROOT"
echo "Device:       $DEVICE"
echo ""

if [[ ! -d "$LINEAGE_ROOT/frameworks/base" ]]; then
    echo "ERROR: Not an AOSP/LineageOS source tree: $LINEAGE_ROOT" >&2
    exit 1
fi

for patch in "${PATCHES[@]}"; do
    if [[ ! -f "$SCRIPT_DIR/$patch" ]]; then
        echo "ERROR: Missing patch file: $SCRIPT_DIR/$patch" >&2
        exit 1
    fi
done

apply_one() {
    local patch="$1"
    local rel="${PATCH_REPOS[$patch]}"
    local repo="$LINEAGE_ROOT/$rel"
    local patch_path="$SCRIPT_DIR/$patch"

    if [[ ! -d "$repo/.git" && ! -d "$repo" ]]; then
        echo "ERROR: Repo path missing: $repo" >&2
        exit 1
    fi

    echo "--- $patch  ->  $rel"

    # Idempotency: if FakeLocation markers already present in expected files, skip apply
    if [[ "$MODE" == "apply" ]]; then
        if git -C "$repo" apply --reverse --check "$patch_path" >/dev/null 2>&1; then
            # reverse would succeed => patch is currently applied
            echo "  already applied, skipping"
            return 0
        fi
    fi

    case "$MODE" in
        check)
            if git -C "$repo" apply --check "$patch_path"; then
                echo "  check OK"
            else
                echo "  check FAILED" >&2
                return 1
            fi
            ;;
        reverse)
            if git -C "$repo" apply --reverse --check "$patch_path" >/dev/null 2>&1; then
                git -C "$repo" apply --reverse "$patch_path"
                echo "  reversed"
            else
                echo "  not applied (or reverse context mismatch), skipping"
            fi
            ;;
        apply)
            if git -C "$repo" apply --check "$patch_path"; then
                git -C "$repo" apply "$patch_path"
                echo "  applied"
            else
                echo "  ERROR: git apply --check failed for $patch" >&2
                echo "  Try:  cd $repo && git apply --reject --whitespace=fix $patch_path" >&2
                return 1
            fi
            ;;
    esac
}

fail=0
for patch in "${PATCHES[@]}"; do
    if ! apply_one "$patch"; then
        fail=1
    fi
done

if [[ $fail -ne 0 ]]; then
    echo ""
    echo "ERROR: One or more patches failed. Tree may be partially modified." >&2
    exit 1
fi

if [[ "$MODE" == "apply" ]]; then
    echo ""
    echo "=== Verify markers ==="
    grep -Rsn "FakeLocation" \
        "$LINEAGE_ROOT/frameworks/base/services/core/java/com/android/server/location" \
        "$LINEAGE_ROOT/frameworks/base/packages/SystemUI/src/com/android/systemui" \
        "$LINEAGE_ROOT/packages/services/Telephony/src/com/android/phone/PhoneInterfaceManager.java" \
        "$LINEAGE_ROOT/packages/modules/Wifi/service/java/com/android/server/wifi/WifiServiceImpl.java" \
        "$LINEAGE_ROOT/packages/modules/Connectivity/service/src/com/android/server/ConnectivityService.java" \
        2>/dev/null | head -40 || true

    echo ""
    echo "=== Apply complete ==="
    echo ""
    echo "Build (full ROM recommended — Wifi/Connectivity ship as APEX):"
    echo "  cd $LINEAGE_ROOT"
    echo "  source build/envsetup.sh"
    echo "  breakfast $DEVICE"
    echo "  mka bacon"
    echo ""
    echo "Or incremental (framework + SystemUI + Telephony only; no Wifi/Connectivity APEX):"
    echo "  mka services SystemUI TeleService"
    echo ""
    echo "Flash full zip from:"
    echo "  out/target/product/${DEVICE}/lineage-*.zip"
    echo ""
    echo "Activate:"
    echo "  adb shell settings put global fake_location_coords \"39.9042,116.4074\""
    echo "  adb shell settings delete global fake_location_coords"
    echo "  adb logcat -s FakeLocation:D FakeLocationManager:D"
fi

if [[ "$MODE" == "check" ]]; then
    echo ""
    echo "=== All patches check OK ==="
fi

if [[ "$MODE" == "reverse" ]]; then
    echo ""
    echo "=== Reverse complete ==="
fi
