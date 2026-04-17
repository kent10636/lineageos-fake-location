/*
 * Copyright (C) 2024 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.location;

import android.content.Context;
import android.database.ContentObserver;
import android.location.Location;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.util.Calendar;
import java.util.Random;
import java.util.TimeZone;

/**
 * FakeLocationManager — system-level location spoofing for LineageOS.
 *
 * Trigger: Settings.Global key "fake_location_coords" = "lat,lng"
 *          e.g. "39.9042,116.4074"  → active
 *          absent or empty          → inactive (passthrough)
 *
 * Survives reboot. No SELinux issues. Changed via QS tile or:
 *   adb shell settings put global fake_location_coords "39.9042,116.4074"
 *   adb shell settings delete global fake_location_coords
 *
 * Side-effect on state change: while fake is active, this class forces
 * Settings.Global.WIFI_SCAN_ALWAYS_AVAILABLE and BLE_SCAN_ALWAYS_AVAILABLE
 * to 0 and saves their prior values; on deactivation the prior values are
 * restored. This mirrors the user-facing "OS-level Wi-Fi/BT scanning off"
 * state that tolerant third-party SDKs (e.g. Baidu LBS) degrade into
 * cleanly, rather than the "scanning enabled but 0 APs" state that they
 * flag as anomalous and refuse to emit a position for.
 */
public class FakeLocationManager {

    private static final String TAG = "FakeLocationManager";
    private static final boolean DEBUG = false;

    private static final String SETTINGS_KEY = "fake_location_coords";

    // Keys for Wi-Fi/BT scan-state save/restore (see class javadoc).
    // These are in Settings.Global so state survives system_server restart.
    private static final String SAVED_WIFI_SCAN_KEY = "fake_location_saved_wifi_scan";
    private static final String SAVED_BLE_SCAN_KEY  = "fake_location_saved_ble_scan";
    private static final String WIFI_SCAN_ALWAYS_KEY = "wifi_scan_always_enabled";
    private static final String BLE_SCAN_ALWAYS_KEY  = "ble_scan_always_enabled";

    // Jitter: ±2–5m random offset per reading
    private static final double METER_TO_DEG_LAT = 0.000009;
    private static final double METER_TO_DEG_LNG = 0.000011;
    private static final double OFFSET_MIN_METERS = 2.0;
    private static final double OFFSET_MAX_METERS = 5.0;

    // Drift: ≤2m per 10–20s, clamped to 10m total
    private static final double DRIFT_MAX_METERS = 2.0;
    private static final long DRIFT_INTERVAL_MIN_MS = 10_000;
    private static final long DRIFT_INTERVAL_MAX_MS = 20_000;

    // Reported accuracy: 5–12m
    private static final float ACCURACY_MIN = 5.0f;
    private static final float ACCURACY_MAX = 12.0f;

    private static volatile FakeLocationManager sInstance;

    private final Context mContext;
    private final Random mRandom = new Random();
    private final Object mLock = new Object();

    // Intentionally never quit — singleton lives for process lifetime
    private HandlerThread mObserverThread;

    // Cache — all fields below must only be accessed under mLock
    private boolean mCacheValid = false;
    private boolean mFakeActive = false;
    private double mBaseLat = 0.0;
    private double mBaseLng = 0.0;

    // Drift state
    private double mDriftOffsetLat = 0.0;
    private double mDriftOffsetLng = 0.0;
    private long mLastDriftTime = 0;
    private long mNextDriftInterval = 0;

    private int mCallCount = 0;

    // Last fake position — shared between createFakeLocation() and createFakeNmeaSentences()
    private double mLastFakeLat = 0.0;
    private double mLastFakeLng = 0.0;
    private boolean mHasLastFakePos = false;

    private FakeLocationManager(Context context) {
        mContext = context.getApplicationContext();
        mObserverThread = new HandlerThread("FakeLocationObserver");
        mObserverThread.start();
        mContext.getContentResolver().registerContentObserver(
            Settings.Global.getUriFor(SETTINGS_KEY),
            false,
            new ContentObserver(new Handler(mObserverThread.getLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    synchronized (mLock) {
                        mCacheValid = false;
                    }
                    if (DEBUG) Log.d(TAG, "Settings changed, cache invalidated");
                }
            });
        if (DEBUG) Log.d(TAG, "FakeLocationManager created, key=" + SETTINGS_KEY);
    }


    /**
     * Context-free static helper for use in classes without a stored Context.
     * Safe to call at any time; returns false if singleton not yet initialized.
     */
    public static boolean isFakeActive() {
        FakeLocationManager inst = sInstance;
        if (inst == null) return false;
        return inst.isFakeLocationActive();
    }

    public static FakeLocationManager getInstance(Context context) {
        if (sInstance == null) {
            synchronized (FakeLocationManager.class) {
                if (sInstance == null) {
                    sInstance = new FakeLocationManager(context);
                }
            }
        }
        return sInstance;
    }

    /** Check if fake location is active. Uses ContentObserver-invalidated cache. */
    public boolean isFakeLocationActive() {
        boolean stateChangedToActive = false;
        boolean stateChangedToInactive = false;
        boolean currentState;
        synchronized (mLock) {
            if (!mCacheValid) {
                boolean wasActive = mFakeActive;
                mFakeActive = readFromSettings();
                mCacheValid = true;
                if (mFakeActive != wasActive) {
                    Log.i(TAG, "State changed: active=" + mFakeActive);
                    stateChangedToActive = mFakeActive;
                    stateChangedToInactive = !mFakeActive;
                }
            }
            currentState = mFakeActive;
        }
        // Toggle scan settings outside the lock — putInt() may block on binder
        // into the settings provider and we must not hold mLock across that.
        if (stateChangedToActive) {
            saveAndDisableScanSettings();
        } else if (stateChangedToInactive) {
            restoreScanSettings();
        }
        return currentState;
    }

    /** Create a fake Location object for the given provider. */
    public Location createFakeLocation(String provider) {
        if (!isFakeLocationActive()) return null;

        synchronized (mLock) {
            updateDrift();

            double offsetMeters = OFFSET_MIN_METERS
                    + mRandom.nextDouble() * (OFFSET_MAX_METERS - OFFSET_MIN_METERS);
            double offsetAngle = mRandom.nextDouble() * 2.0 * Math.PI;
            double lat = mBaseLat + mDriftOffsetLat
                    + Math.cos(offsetAngle) * offsetMeters * METER_TO_DEG_LAT;
            double lng = mBaseLng + mDriftOffsetLng
                    + Math.sin(offsetAngle) * offsetMeters * METER_TO_DEG_LNG;
            mLastFakeLat = lat;
            mLastFakeLng = lng;
            mHasLastFakePos = true;

            Location location = new Location(
                    provider != null ? provider : LocationManager.GPS_PROVIDER);
            location.setLatitude(lat);
            location.setLongitude(lng);
            location.setAltitude(0.0);
            location.setAccuracy(ACCURACY_MIN + mRandom.nextFloat() * (ACCURACY_MAX - ACCURACY_MIN));
            location.setSpeed(0.0f);
            location.setBearing(0.0f);
            location.setTime(System.currentTimeMillis());
            location.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());

            Bundle extras = new Bundle();
            extras.putInt("satellites", 8 + mRandom.nextInt(6));
            location.setExtras(extras);

            mCallCount++;
            if (DEBUG && (mCallCount % 50 == 1)) {
                Log.d(TAG, "createFakeLocation #" + mCallCount
                        + " provider=" + provider + " lat=" + lat + " lng=" + lng);
            }
            return location;
        }
    }

    /** Replace coordinates in an existing Location with fake ones. */
    public Location applyFakeLocation(Location original) {
        if (original == null || !isFakeLocationActive()) return original;

        Location fake = createFakeLocation(original.getProvider());
        if (fake == null) return original;

        original.setLatitude(fake.getLatitude());
        original.setLongitude(fake.getLongitude());
        original.setAltitude(0.0);
        original.setAccuracy(fake.getAccuracy());
        original.setSpeed(0.0f);
        original.setBearing(0.0f);
        original.setTime(System.currentTimeMillis());
        original.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());

        Bundle extras = original.getExtras();
        if (extras == null) extras = new Bundle();
        extras.putInt("satellites", 8 + mRandom.nextInt(6));
        extras.remove("mockProvider");
        original.setExtras(extras);
        return original;
    }

    /**
     * Generate fake NMEA sentences ($GPGGA + $GPRMC).
     * Coordinates are consistent with createFakeLocation() (same drift snapshot).
     * Returns null if fake is not active.
     */
    public String[] createFakeNmeaSentences() {
        if (!isFakeLocationActive()) return null;

        synchronized (mLock) {
            // Use last position from createFakeLocation() for consistency.
            // If no position has been computed yet, fall back to base+drift.
            double lat, lng;
            if (mHasLastFakePos) {
                lat = mLastFakeLat;
                lng = mLastFakeLng;
            } else {
                updateDrift();
                lat = mBaseLat + mDriftOffsetLat;
                lng = mBaseLng + mDriftOffsetLng;
                mLastFakeLat = lat;
                mLastFakeLng = lng;
                mHasLastFakePos = true;
            }

            String nmeaLat = toNmeaLat(lat);
            String latDir  = lat >= 0 ? "N" : "S";
            String nmeaLng = toNmeaLng(lng);
            String lngDir  = lng >= 0 ? "E" : "W";

            Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            String time = String.format(java.util.Locale.US, "%02d%02d%02d.00",
                    cal.get(Calendar.HOUR_OF_DAY),
                    cal.get(Calendar.MINUTE),
                    cal.get(Calendar.SECOND));
            String date = String.format(java.util.Locale.US, "%02d%02d%02d",
                    cal.get(Calendar.DAY_OF_MONTH),
                    cal.get(Calendar.MONTH) + 1,
                    cal.get(Calendar.YEAR) % 100);

            int sats = 8 + mRandom.nextInt(6);

            String ggaBody = String.format(java.util.Locale.US,
                    "GPGGA,%s,%s,%s,%s,%s,1,%02d,1.2,0.0,M,0.0,M,,",
                    time, nmeaLat, latDir, nmeaLng, lngDir, sats);
            String rmcBody = String.format(java.util.Locale.US,
                    "GPRMC,%s,A,%s,%s,%s,%s,0.0,0.0,%s,,,A",
                    time, nmeaLat, latDir, nmeaLng, lngDir, date);

            String gga = "$" + ggaBody + "*" + nmeaChecksum(ggaBody);
            String rmc = "$" + rmcBody + "*" + nmeaChecksum(rmcBody);

            if (DEBUG) Log.d(TAG, "createFakeNmeaSentences: " + gga);
            return new String[]{gga, rmc};
        }
    }

    // ——— Private helpers ———

    private boolean readFromSettings() {
        String coords = Settings.Global.getString(
                mContext.getContentResolver(), SETTINGS_KEY);

        if (coords == null || coords.trim().isEmpty()) {
            if (mFakeActive) Log.i(TAG, "Deactivated via Settings");
            return false;
        }

        String[] parts = coords.trim().split(",");
        if (parts.length < 2) {
            Log.w(TAG, "Invalid format in Settings: " + coords);
            return false;
        }

        try {
            double lat = Double.parseDouble(parts[0].trim());
            double lng = Double.parseDouble(parts[1].trim());

            if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) {
                Log.w(TAG, "Out of range: lat=" + lat + " lng=" + lng);
                return false;
            }

            if (mBaseLat != lat || mBaseLng != lng) {
                mBaseLat = lat;
                mBaseLng = lng;
                mDriftOffsetLat = 0.0;
                mDriftOffsetLng = 0.0;
                mLastDriftTime = SystemClock.elapsedRealtime();
                mNextDriftInterval = randomDriftInterval();
                Log.i(TAG, "Coordinates updated: " + lat + "," + lng);
            }

            if (!mFakeActive) Log.i(TAG, "*** ACTIVATED *** -> " + lat + "," + lng);
            return true;

        } catch (NumberFormatException e) {
            Log.w(TAG, "Parse error in Settings: " + coords);
            return false;
        }
    }

    private void updateDrift() {
        long now = SystemClock.elapsedRealtime();
        if (mLastDriftTime == 0) {
            mLastDriftTime = now;
            mNextDriftInterval = randomDriftInterval();
            return;
        }
        if (now - mLastDriftTime >= mNextDriftInterval) {
            double driftMeters = mRandom.nextDouble() * DRIFT_MAX_METERS;
            double driftAngle  = mRandom.nextDouble() * 2.0 * Math.PI;
            mDriftOffsetLat += Math.cos(driftAngle) * driftMeters * METER_TO_DEG_LAT;
            mDriftOffsetLng += Math.sin(driftAngle) * driftMeters * METER_TO_DEG_LNG;

            double totalDrift = Math.sqrt(
                    Math.pow(mDriftOffsetLat / METER_TO_DEG_LAT, 2)
                    + Math.pow(mDriftOffsetLng / METER_TO_DEG_LNG, 2));
            if (totalDrift > 10.0) {
                double scale = 10.0 / totalDrift;
                mDriftOffsetLat *= scale;
                mDriftOffsetLng *= scale;
            }
            mLastDriftTime = now;
            mNextDriftInterval = randomDriftInterval();
        }
    }

    /**
     * Save current Wi-Fi / BLE "scan always available" flags into our own
     * Settings.Global keys, then force both to 0. Mirrors the state the user
     * would enter by manually turning off "Wi-Fi scanning" and "Bluetooth
     * scanning" in system Settings → Location.
     *
     * Third-party SDKs (Baidu LBS in particular) treat "scanning enabled but
     * 0 results" as an anomalous environment and refuse to produce a fix.
     * With the flags at 0 they fall back cleanly to GPS-only mode.
     */
    private void saveAndDisableScanSettings() {
        try {
            android.content.ContentResolver cr = mContext.getContentResolver();
            int wifi = Settings.Global.getInt(cr, WIFI_SCAN_ALWAYS_KEY, 1);
            int ble  = Settings.Global.getInt(cr, BLE_SCAN_ALWAYS_KEY,  1);
            Settings.Global.putInt(cr, SAVED_WIFI_SCAN_KEY, wifi);
            Settings.Global.putInt(cr, SAVED_BLE_SCAN_KEY,  ble);
            Settings.Global.putInt(cr, WIFI_SCAN_ALWAYS_KEY, 0);
            Settings.Global.putInt(cr, BLE_SCAN_ALWAYS_KEY,  0);
            Log.i(TAG, "Scan settings disabled (saved wifi=" + wifi + " ble=" + ble + ")");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to disable scan settings", t);
        }
    }

    /** Restore Wi-Fi / BLE scan flags from the saved snapshot, then clear it. */
    private void restoreScanSettings() {
        try {
            android.content.ContentResolver cr = mContext.getContentResolver();
            int wifi = Settings.Global.getInt(cr, SAVED_WIFI_SCAN_KEY, 1);
            int ble  = Settings.Global.getInt(cr, SAVED_BLE_SCAN_KEY,  1);
            Settings.Global.putInt(cr, WIFI_SCAN_ALWAYS_KEY, wifi);
            Settings.Global.putInt(cr, BLE_SCAN_ALWAYS_KEY,  ble);
            // Clear the saved-state keys so a future activation re-snapshots fresh.
            Settings.Global.putString(cr, SAVED_WIFI_SCAN_KEY, null);
            Settings.Global.putString(cr, SAVED_BLE_SCAN_KEY,  null);
            Log.i(TAG, "Scan settings restored (wifi=" + wifi + " ble=" + ble + ")");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to restore scan settings", t);
        }
    }

    private long randomDriftInterval() {
        return DRIFT_INTERVAL_MIN_MS
                + (long)(mRandom.nextDouble() * (DRIFT_INTERVAL_MAX_MS - DRIFT_INTERVAL_MIN_MS));
    }

    private static String toNmeaLat(double decimalDegrees) {
        double absDeg = Math.abs(decimalDegrees);
        int degrees = (int) absDeg;
        double minutes = (absDeg - degrees) * 60.0;
        return String.format(java.util.Locale.US, "%02d%07.4f", degrees, minutes);
    }

    private static String toNmeaLng(double decimalDegrees) {
        double absDeg = Math.abs(decimalDegrees);
        int degrees = (int) absDeg;
        double minutes = (absDeg - degrees) * 60.0;
        return String.format(java.util.Locale.US, "%03d%07.4f", degrees, minutes);
    }

    private static String nmeaChecksum(String body) {
        int cs = 0;
        for (char c : body.toCharArray()) {
            cs ^= (byte) c;
        }
        return String.format(java.util.Locale.US, "%02X", cs);
    }
}
