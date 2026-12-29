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

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.util.MemoryIntArray;

import java.io.IOException;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * FakeLocationManager — system-level location spoofing for LineageOS.
 *
 * Trigger: Settings.Global key "fake_location_coords" = "lat,lng"
 *          e.g. "39.9042,116.4074"  → active
 *          absent or empty          → inactive (passthrough)
 *
 * Lifecycle:
 *  - Created and initialised by LocationManagerService.onSystemReady() with the
 *    system_server Context ({@link #onSystemReady(Context)}).
 *  - Every boot starts with fake location OFF: the setting is cleared (the last
 *    coordinates are kept in "fake_location_last_coords" so the QS dialog can
 *    pre-fill them) and the Wi-Fi/BT scan settings are restored from the
 *    snapshot if one was left behind.
 *  - All later on/off transitions are handled in exactly one place: the
 *    ContentObserver on the setting ({@link #onSettingsChanged(boolean)}).
 *
 * Wi-Fi and BLE scanning are handled independently. Only a verified change
 * from on to off creates a restorable snapshot. A later edit by the user,
 * including turning scanning on and back off, invalidates that snapshot.
 *
 * Position model: first-order Gauss-Markov drift (correlated, mean-reverting)
 * around the configured coordinate, with a soft hard-cap
 * ("fake_location_max_drift_m", default 10 m). Longitude offsets are scaled by
 * 1/cos(latitude).
 *
 * Satellites: a synthetic constellation (GPS/BeiDou/GLONASS/Galileo, 10–14 SVs)
 * with slowly changing azimuth/elevation; {@link #createFakeGnssStatus()} and
 * the "satellites" extra of fake Locations are derived from the same snapshot.
 */
public class FakeLocationManager {

    private static final String TAG = "FakeLocationManager";
    private static final boolean DEBUG = false;

    private static final String SETTINGS_KEY = "fake_location_coords";
    /** Last coordinates in use before fake location was turned off (QS dialog pre-fill). */
    private static final String LAST_COORDS_KEY = "fake_location_last_coords";
    /** Hard cap (meters) on distance from the configured coordinate. Default 10. */
    private static final String MAX_DRIFT_KEY = "fake_location_max_drift_m";

    // Keys for Wi-Fi/BT scan-state save/restore (see class javadoc).
    // These are in Settings.Global so state survives system_server restart.
    private static final String SAVED_WIFI_SCAN_KEY = "fake_location_saved_wifi_scan";
    private static final String SAVED_BLE_SCAN_KEY  = "fake_location_saved_ble_scan";
    private static final String WIFI_SCAN_ALWAYS_KEY = "wifi_scan_always_enabled";
    private static final String BLE_SCAN_ALWAYS_KEY  = "ble_scan_always_enabled";

    // ——— Position model (Gauss-Markov) ———
    private static final double METERS_PER_DEG_LAT = 111_320.0;
    private static final double DEFAULT_MAX_DRIFT_M = 10.0;
    private static final double MIN_MAX_DRIFT_M = 0.5;
    private static final double MAX_MAX_DRIFT_M = 1000.0;
    /** Correlation time of the horizontal drift. */
    private static final double DRIFT_TAU_S = 120.0;
    /** Stationary per-axis std-dev; radial mean ≈ 1.25σ ≈ 3 m. Scaled down for small caps. */
    private static final double DRIFT_SIGMA_M = 2.5;
    /** Small fix-to-fix measurement noise on top of the drift. */
    private static final double WHITE_NOISE_M = 0.15;
    /** Fraction of the cap where the soft pull-back starts. */
    private static final double SOFT_KNEE = 0.6;
    /** Calls closer together than this reuse the same model step (GLP + LPM in one fix). */
    private static final long MIN_STEP_NANOS = 50_000_000L;

    // Reported accuracy: Gauss-Markov around 4.5 m, clamped to [2.5, 9] m.
    private static final double ACC_MEAN_M = 4.5;
    private static final double ACC_SIGMA_M = 0.9;
    private static final double ACC_TAU_S = 30.0;
    private static final double ACC_MIN_M = 2.5;
    private static final double ACC_MAX_M = 9.0;

    private static volatile FakeLocationManager sInstance;
    private static final CopyOnWriteArrayList<Runnable> sStateListeners =
            new CopyOnWriteArrayList<>();

    private static final CopyOnWriteArrayList<Runnable> sFixListeners =
            new CopyOnWriteArrayList<>();

    private static final CopyOnWriteArrayList<Runnable> sTileListeners =
            new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<Runnable> sCellListeners =
            new CopyOnWriteArrayList<>();
    private final AtomicBoolean mLocationRefreshPending = new AtomicBoolean();
    private volatile LocationSettingSnapshot mLocationSetting;

    private final Context mContext;
    private final Random mRandom = new Random();
    /** Guards model / coordinate state below. Never held across binder calls. */
    private final Object mLock = new Object();
    /** Serialises on/off transitions (observer thread + boot reset). */
    private final Object mTransitionLock = new Object();
    private final HandlerThread mObserverThread;
    private final Handler mHandler;

    private final ScanSetting mBleScan = new ScanSetting(BLE_SCAN_ALWAYS_KEY, SAVED_BLE_SCAN_KEY);
    private final ScanSetting mWifiScan = new ScanSetting(WIFI_SCAN_ALWAYS_KEY, SAVED_WIFI_SCAN_KEY);
    // The Wi-Fi service loads its settings asynchronously during system startup.
    private boolean mWifiReady; // guarded by mTransitionLock
    private volatile boolean mFakeActive = false;
    private volatile long mFixGeneration;

    // ——— guarded by mLock ———
    private String mCoordsRaw = null;
    private double mBaseLat = 0.0;
    private double mBaseLng = 0.0;
    private double mMaxDriftM = DEFAULT_MAX_DRIFT_M;

    private long mLastStepNanos = 0;
    private double mDriftEastM = 0.0;
    private double mDriftNorthM = 0.0;
    private double mOutEastM = 0.0;
    private double mOutNorthM = 0.0;
    private double mAccDevM = 0.0;

    // NMEA has its own snapshot. Reading it never creates a report or advances the model.
    private LocationSettingSnapshot mNmeaSetting;
    private double mNmeaLat;
    private double mNmeaLng;

    private FakeSat[] mSats;
    private long mSatEpochNanos;
    private long mSatSnapshotSecond = Long.MIN_VALUE;
    private SatSnapshot mSatSnapshot;

    private FakeLocationManager(Context context) {
        Context app = context.getApplicationContext();
        mContext = app != null ? app : context;
        // Intentionally never quit — singleton lives for process lifetime
        mObserverThread = new HandlerThread("FakeLocationObserver");
        mObserverThread.start();
        mHandler = new Handler(mObserverThread.getLooper());
        final Uri driftUri = Settings.Global.getUriFor(MAX_DRIFT_KEY);
        ContentObserver observer = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                boolean coordinatesChanged = !driftUri.equals(uri);
                // Invalidate the display before potentially slow scan-setting writes.
                if (coordinatesChanged) notifyListeners(sTileListeners);
                onSettingsChanged(coordinatesChanged);
            }
        };
        ContentResolver cr = mContext.getContentResolver();
        cr.registerContentObserver(Settings.Global.getUriFor(SETTINGS_KEY), false, observer);
        cr.registerContentObserver(driftUri, false, observer);
        if (DEBUG) Log.d(TAG, "FakeLocationManager created, key=" + SETTINGS_KEY);
    }

    /** Thread-safe lazy singleton (double-checked locking on a volatile field). */
    public static FakeLocationManager getInstance(Context context) {
        FakeLocationManager inst = sInstance;
        if (inst == null) {
            synchronized (FakeLocationManager.class) {
                inst = sInstance;
                if (inst == null) {
                    inst = new FakeLocationManager(context);
                    sInstance = inst;
                }
            }
        }
        return inst;
    }

    /** Returns the singleton if it was already created, otherwise null. Never creates it. */
    public static FakeLocationManager peekInstance() {
        return sInstance;
    }

    /**
     * Context-free static helper for use in classes without a stored Context.
     * Safe to call at any time; returns false if singleton not yet initialized.
     */
    public static boolean isFakeActive() {
        FakeLocationManager inst = sInstance;
        return inst != null && inst.mFakeActive;
    }

    /**
     * Registers a callback run (on the FakeLocationObserver thread) after every
     * on/off transition. Used by GNSS to update satellite status.
     */
    public static void addStateListener(Runnable listener) {
        if (listener != null) sStateListeners.add(listener);
    }

    /** Provider clocks also need to restart when coordinates change while enabled. */
    public static void addFixListener(Runnable listener) {
        sFixListeners.addIfAbsent(listener);
    }

    public static void removeFixListener(Runnable listener) {
        sFixListeners.remove(listener);
    }

    /** A new generation starts on activation or a coordinate change. Zero means inactive. */
    public static long activeFixGeneration() {
        FakeLocationManager inst = sInstance;
        return inst != null && inst.mFakeActive ? inst.mFixGeneration : 0;
    }

    /**
     * Called once from LocationManagerService.onSystemReady() with the system
     * Context. Creates the singleton and forces fake location OFF for this boot.
     */
    public static void onSystemReady(Context systemContext) {
        getInstance(systemContext).resetOnBoot();
    }

    static void onBootCompleted() {
        FakeLocationManager inst = sInstance;
        if (inst == null) return;
        inst.mHandler.post(() -> {
            synchronized (inst.mTransitionLock) {
                inst.mWifiReady = true;
                inst.mWifiScan.update(inst.mFakeActive);
            }
        });
    }

    /**
     * Check again at native handoff. A write can precede the observer, and getString()
     * alone cannot distinguish a deleted setting from a failed SettingsProvider call.
     */
    public static boolean allowNativeLocationFix() {
        FakeLocationManager inst = sInstance;
        if (inst == null || inst.mFakeActive) return false;
        final long token = Binder.clearCallingIdentity();
        try {
            Bundle result = inst.mContext.getContentResolver().call(Settings.Global.CONTENT_URI,
                    Settings.CALL_METHOD_GET_GLOBAL, SETTINGS_KEY, null);
            return result != null && result.containsKey(Settings.NameValueTable.VALUE)
                    && TextUtils.isEmpty(result.getString(Settings.NameValueTable.VALUE))
                    && !inst.mFakeActive;
        } catch (RuntimeException e) {
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    /**
     * Require both a successful settings read and the same version on either side
     * of the read. In particular, a complete on/off cycle can precede the observer.
     */
    public static LocationSettingSnapshot getVerifiedNativeLocationAccess() {
        LocationSettingSnapshot access = getNativeLocationAccess();
        return access != null && allowNativeLocationFix() && access == getNativeLocationAccess()
                ? access : null;
    }

    /**
     * Identity of one verified coordinate setting. The provider owns the shared array.
     * Keep the original snapshot with queued data rather than reassigning its version.
     */
    public static final class LocationSettingSnapshot {
        private final MemoryIntArray mVersions;
        private final int mIndex;
        private final int mVersion;
        private final boolean mOff;
        private final long mFixGeneration;
        private final long mStartRealtimeNanos;
        private final long mStartUtcMillis;
        // Only this opaque identity crosses into the Wi-Fi module.
        private final Binder mRttAccess = new Binder();

        @SuppressWarnings("deprecation") // Distinguish an explicit null from a wrong value type.
        private LocationSettingSnapshot(Bundle result) {
            mVersions = result.getParcelable(Settings.CALL_METHOD_TRACK_GENERATION_KEY,
                    MemoryIntArray.class);
            mIndex = result.getInt(Settings.CALL_METHOD_GENERATION_INDEX_KEY, -1);
            mVersion = result.getInt(Settings.CALL_METHOD_GENERATION_KEY, -1);
            Object value = result.get(Settings.NameValueTable.VALUE);
            mOff = value == null || "".equals(value);
            mFixGeneration = activeFixGeneration();
            mStartRealtimeNanos = SystemClock.elapsedRealtimeNanos();
            mStartUtcMillis = System.currentTimeMillis();
        }

        public long getStartRealtimeNanos() {
            return mStartRealtimeNanos;
        }

        public boolean isSimulated() {
            return !mOff;
        }

        /** A provider or HAL can batch fixes before the framework first sees them. */
        public boolean includesFix(Location fix) {
            return fix.getElapsedRealtimeNanos() >= mStartRealtimeNanos;
        }

        private boolean isCurrent() {
            try {
                return mVersions != null && mIndex >= 0 && mVersion > 0
                        && mVersions.get(mIndex) == mVersion;
            } catch (IOException | RuntimeException e) {
                return false;
            }
        }

        private boolean matches(LocationSettingSnapshot other) {
            return other != null && mVersions == other.mVersions && mIndex == other.mIndex
                    && mVersion == other.mVersion && mOff == other.mOff
                    && mFixGeneration == other.mFixGeneration;
        }
    }

    /**
     * Legacy GNSS HALs can use JNI receipt time for elapsed realtime. Also check
     * the UTC fix and transition times before queueing a hardware geofence event.
     * Monitor availability reports have no transition timestamp.
     */
    public static BooleanSupplier captureHardwareGeofenceAccess(Location fix, Long transitionMs) {
        LocationSettingSnapshot access = getNativeLocationAccess();
        if (access == null || fix == null || !access.includesFix(fix)
                || fix.getElapsedRealtimeNanos() > SystemClock.elapsedRealtimeNanos()) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (fix.getTime() < access.mStartUtcMillis || fix.getTime() > now
                || (transitionMs != null
                        && (transitionMs < access.mStartUtcMillis || transitionMs > now))) {
            return null;
        }
        return () -> access == getVerifiedNativeLocationAccess();
    }

    /** Capture once at the source. These snapshot lookups do not call SettingsProvider. */
    public static LocationSettingSnapshot getLocationAccess() {
        return getLocationSetting(isFakeActive());
    }

    /** A null result requires withholding native data. */
    public static LocationSettingSnapshot getNativeLocationAccess() {
        return getLocationSetting(false);
    }

    /** A null result requires skipping this simulated epoch. */
    public static LocationSettingSnapshot getSimulatedLocationAccess() {
        return getLocationSetting(true);
    }

    private static LocationSettingSnapshot getLocationSetting(boolean simulated) {
        FakeLocationManager inst = sInstance;
        if (inst == null || inst.mFakeActive != simulated) return null;
        LocationSettingSnapshot access = inst.mLocationSetting;
        if (access == null || !access.isCurrent()) {
            // An absent custom key shares its version with other absent settings. An
            // unrelated insertion can invalidate it without notifying our observer.
            inst.requestLocationRefresh();
            return null;
        }
        if (access.isSimulated() != simulated || access != inst.mLocationSetting
                || inst.mFakeActive != simulated
                || access.mFixGeneration != activeFixGeneration()) return null;
        return access;
    }

    /** A quick on/off cycle must invalidate ranging operations even before observer delivery. */
    static Binder getRttAccess() {
        LocationSettingSnapshot access = getVerifiedNativeLocationAccess();
        return access == null ? null : access.mRttAccess;
    }

    static void addTileListener(Runnable listener) {
        sTileListeners.addIfAbsent(listener);
    }

    /** Empty means confirmed off. Null means the tile must not claim either state. */
    static String getAppliedCoordinates() {
        LocationSettingSnapshot access = getLocationAccess();
        if (access == null) return null;
        if (!access.isSimulated()) {
            return access == getVerifiedNativeLocationAccess() ? "" : null;
        }
        FakeLocationManager inst = sInstance;
        final String coords;
        synchronized (inst.mLock) {
            coords = inst.mCoordsRaw;
        }
        return !TextUtils.isEmpty(coords) && access == getSimulatedLocationAccess()
                ? coords : null;
    }

    public static void addCellLocationListener(Runnable listener) {
        sCellListeners.addIfAbsent(listener);
    }

    private void requestLocationRefresh() {
        if (!mLocationRefreshPending.compareAndSet(false, true)) return;
        mHandler.post(() -> {
            mLocationRefreshPending.set(false);
            refreshLocationSetting();
        });
    }

    private LocationSettingSnapshot readLocationSetting() {
        Bundle args = new Bundle();
        args.putString(Settings.CALL_METHOD_TRACK_GENERATION_KEY, null);
        Bundle result = mContext.getContentResolver().call(Settings.Global.CONTENT_URI,
                Settings.CALL_METHOD_GET_GLOBAL, SETTINGS_KEY, args);
        if (result == null || !result.containsKey(Settings.NameValueTable.VALUE)) return null;
        // A refresh can run before the observer has applied newly written coordinates.
        if (mFakeActive) {
            String coords = result.getString(Settings.NameValueTable.VALUE);
            synchronized (mLock) {
                if (coords == null || !coords.trim().equals(mCoordsRaw)) return null;
            }
        }
        return new LocationSettingSnapshot(result);
    }

    /** Runs on the settings observer thread, outside system service locks. */
    private void refreshLocationSetting() {
        LocationSettingSnapshot previous = mLocationSetting;
        LocationSettingSnapshot next = null;
        try {
            // SettingsProvider reads the value and attaches its generation separately.
            // Verify both reads use the same slot, including after insert/delete.
            LocationSettingSnapshot first = readLocationSetting();
            if (first != null && first.matches(readLocationSetting()) && first.isCurrent()) {
                next = first;
            }
        } catch (RuntimeException e) {
            // An unavailable setting cannot authorize queued data.
        }
        if (previous == null ? next == null : previous.matches(next)) return;
        mLocationSetting = next;
        // Wake provider clocks only after publication, including recovery from a
        // failed read or a rapid toggle that left the numeric coordinates unchanged.
        notifyListeners(sFixListeners);
        notifyListeners(sTileListeners);
        if ((previous != null && previous.mOff) || (next != null && next.mOff)) {
            notifyListeners(sCellListeners);
        }
    }

    /** Check if fake location is active. */
    public boolean isFakeLocationActive() {
        return mFakeActive;
    }

    // ——— State transitions ———

    private void resetOnBoot() {
        synchronized (mTransitionLock) {
            mFakeActive = false;
            ContentResolver cr = mContext.getContentResolver();
            try {
                String coords = Settings.Global.getString(cr, SETTINGS_KEY);
                if (!TextUtils.isEmpty(coords)) {
                    Settings.Global.putString(cr, LAST_COORDS_KEY, coords);
                    Settings.Global.putString(cr, SETTINGS_KEY, null);
                    Log.i(TAG, "Boot: fake location forced off");
                }
            } catch (Throwable t) {
                Log.w(TAG, "Boot: failed to clear fake location setting", t);
            }
            mBleScan.update(false);
            double maxDrift = readMaxDrift();
            synchronized (mLock) {
                mMaxDriftM = maxDrift;
            }
        }
        requestLocationRefresh();
    }

    /** The single place where on/off transitions are applied. Runs on the observer thread. */
    private void onSettingsChanged(boolean coordinatesChanged) {
        boolean wasActive;
        boolean nowActive;
        final long previousGeneration;
        synchronized (mTransitionLock) {
            wasActive = mFakeActive;
            previousGeneration = mFixGeneration;
            try {
                nowActive = readFromSettings();
            } catch (RuntimeException e) {
                Log.w(TAG, "Location settings unavailable", e);
                return;
            }
            // Publish activation before any synchronous scan-setting writes.
            if (nowActive) mFakeActive = true;
            // A later clear can complete a restore deferred by invalid coordinates.
            if (!nowActive || !wasActive) {
                mBleScan.update(nowActive);
                if (mWifiReady) {
                    mWifiScan.update(nowActive);
                }
            }
            if (!nowActive && wasActive) {
                String last;
                synchronized (mLock) {
                    last = mCoordsRaw;
                }
                if (!TextUtils.isEmpty(last)) {
                    try {
                        Settings.Global.putString(mContext.getContentResolver(),
                                LAST_COORDS_KEY, last);
                    } catch (Throwable t) {
                        Log.w(TAG, "Failed to save last coordinates", t);
                    }
                }
            }
            mFakeActive = nowActive;
        }
        if (coordinatesChanged || wasActive != nowActive || previousGeneration != mFixGeneration) {
            boolean hadSetting = mLocationSetting != null;
            refreshLocationSetting();
            if (!hadSetting && mLocationSetting == null && wasActive != nowActive) {
                // No snapshot was published, but existing requests still need a retry.
                notifyListeners(sFixListeners);
            }
        }
        if (wasActive != nowActive) {
            Log.i(TAG, "State changed: active=" + nowActive);
            notifyListeners(sStateListeners);
        }
    }

    private static void notifyListeners(CopyOnWriteArrayList<Runnable> listeners) {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                Log.w(TAG, "State listener failed", e);
            }
        }
    }

    // ——— Location ———

    /** Create a candidate. Only LocationProviderManager can accept it into location history. */
    public Location createFakeLocation(String provider) {
        if (!mFakeActive) return null;

        synchronized (mLock) {
            if (!mFakeActive) return null;
            stepModelLocked();

            double cap = mMaxDriftM;
            double east = mOutEastM;
            double north = mOutNorthM;
            double r = Math.hypot(east, north);
            if (r > 1e-9) {
                double rc = softCap(r, cap);
                east *= rc / r;
                north *= rc / r;
            }
            double lat = mBaseLat + north / METERS_PER_DEG_LAT;
            double cosLat = Math.max(0.01, Math.cos(Math.toRadians(mBaseLat)));
            double lng = mBaseLng + east / (METERS_PER_DEG_LAT * cosLat);
            if (lat > 90.0) lat = 90.0;
            if (lat < -90.0) lat = -90.0;
            if (lng > 180.0) lng -= 360.0;
            if (lng < -180.0) lng += 360.0;

            float accuracy = (float) clamp(ACC_MEAN_M + mAccDevM, ACC_MIN_M, ACC_MAX_M);

            Location location = new Location(
                    provider != null ? provider : LocationManager.GPS_PROVIDER);
            location.setLatitude(lat);
            location.setLongitude(lng);
            location.setAltitude(0.0);
            location.setAccuracy(accuracy);
            location.setSpeed(0.0f);
            location.setBearing(0.0f);
            location.setTime(System.currentTimeMillis());
            location.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());

            if (LocationManager.NETWORK_PROVIDER.equals(provider)) {
                return location;
            }

            SatSnapshot snap = satSnapshotLocked();
            Bundle extras = new Bundle();
            extras.putInt("satellites", snap.usedCount);
            extras.putInt("meanCn0", snap.meanCn0);
            extras.putInt("maxCn0", snap.maxCn0);
            location.setExtras(extras);

            if (DEBUG) {
                Log.d(TAG, "createFakeLocation provider=" + provider
                        + " lat=" + lat + " lng=" + lng + " acc=" + accuracy);
            }
            return location;
        }
    }

    /** Update NMEA coordinates only from GPS reports accepted in this session. */
    public static void recordGpsFix(Location fix, LocationSettingSnapshot access) {
        FakeLocationManager inst = sInstance;
        if (inst == null) return;
        synchronized (inst.mLock) {
            if (access == null || access != getSimulatedLocationAccess()) return;
            inst.mNmeaSetting = access;
            inst.mNmeaLat = fix.getLatitude();
            inst.mNmeaLng = fix.getLongitude();
        }
    }

    // ——— GNSS status ———

    /**
     * Synthetic GnssStatus consistent with the "satellites" extra of fake
     * Locations (same per-second snapshot). Returns null if inactive.
     */
    public GnssStatus createFakeGnssStatus() {
        if (!mFakeActive) return null;
        SatSnapshot snap;
        synchronized (mLock) {
            snap = satSnapshotLocked();
        }
        GnssStatus.Builder b = new GnssStatus.Builder();
        for (int i = 0; i < snap.constellation.length; i++) {
            boolean used = snap.used[i];
            b.addSatellite(snap.constellation[i], snap.svid[i], snap.cn0[i],
                    snap.elevation[i], snap.azimuth[i],
                    /* hasEphemeris= */ used || snap.cn0[i] > 22f,
                    /* hasAlmanac= */ true,
                    used,
                    /* hasCarrierFrequency= */ true, snap.carrierHz[i],
                    /* hasBasebandCn0DbHz= */ true, Math.max(0f, snap.cn0[i] - 2.5f));
        }
        return b.build();
    }

    // ——— NMEA ———

    /**
     * Generate one epoch of fake NMEA sentences: $GPGGA, $GxGSA (per constellation),
     * $GxGSV (per constellation), $GPRMC and $GPVTG. Use the configured coordinates
     * until GPS has accepted a fix for this generation, then use that GPS position;
     * satellites come from the same per-second snapshot used for GnssStatus and the Location
     * "satellites" extra, so GGA/GSA used counts match. Returns null if inactive.
     */
    public String[] createFakeNmeaSentences(long timestampMs) {
        if (!mFakeActive) return null;

        double lat, lng;
        SatSnapshot snap;
        synchronized (mLock) {
            if (!mFakeActive) return null;
            boolean current = mNmeaSetting != null && mNmeaSetting == mLocationSetting;
            lat = current ? mNmeaLat : mBaseLat;
            lng = current ? mNmeaLng : mBaseLng;
            snap = satSnapshotLocked();
        }

        String nmeaLat = toNmeaLat(lat);
        String latDir  = lat >= 0 ? "N" : "S";
        String nmeaLng = toNmeaLng(lng);
        String lngDir  = lng >= 0 ? "E" : "W";

        // Use the callback timestamp for both UTC fields, even across midnight.
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US);
        cal.setTimeInMillis(timestampMs);
        String time = String.format(Locale.US, "%02d%02d%02d.%03d",
                cal.get(Calendar.HOUR_OF_DAY),
                cal.get(Calendar.MINUTE),
                cal.get(Calendar.SECOND),
                cal.get(Calendar.MILLISECOND));
        String date = String.format(Locale.US, "%02d%02d%02d",
                cal.get(Calendar.DAY_OF_MONTH),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.YEAR) % 100);

        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        out.add(nmea(String.format(Locale.US,
                "GPGGA,%s,%s,%s,%s,%s,1,%02d,%.1f,0.0,M,0.0,M,,",
                time, nmeaLat, latDir, nmeaLng, lngDir, snap.usedCount, NMEA_HDOP)));

        int[] constellations = {GnssStatus.CONSTELLATION_GPS, GnssStatus.CONSTELLATION_GLONASS,
                GnssStatus.CONSTELLATION_GALILEO, GnssStatus.CONSTELLATION_BEIDOU};
        // GSA: one per constellation with used satellites (max 12 ids each)
        for (int c : constellations) {
            StringBuilder ids = new StringBuilder();
            int n = 0;
            for (int i = 0; i < snap.constellation.length && n < 12; i++) {
                if (snap.constellation[i] == c && snap.used[i]) {
                    ids.append(nmeaSvid(c, snap.svid[i])).append(',');
                    n++;
                }
            }
            if (n == 0) continue;
            for (int k = n; k < 12; k++) ids.append(',');
            out.add(nmea(String.format(Locale.US, "%sGSA,A,3,%s%.1f,%.1f,%.1f",
                    nmeaTalker(c), ids, NMEA_PDOP, NMEA_HDOP, NMEA_VDOP)));
        }
        // GSV: all visible satellites per constellation, 4 per sentence
        for (int c : constellations) {
            java.util.ArrayList<Integer> idx = new java.util.ArrayList<>();
            for (int i = 0; i < snap.constellation.length; i++) {
                if (snap.constellation[i] == c) idx.add(i);
            }
            if (idx.isEmpty()) continue;
            int total = (idx.size() + 3) / 4;
            for (int m = 0; m < total; m++) {
                StringBuilder body = new StringBuilder(String.format(Locale.US,
                        "%sGSV,%d,%d,%02d", nmeaTalker(c), total, m + 1, idx.size()));
                for (int j = m * 4; j < Math.min(idx.size(), m * 4 + 4); j++) {
                    int i = idx.get(j);
                    body.append(String.format(Locale.US, ",%02d,%02d,%03d,%02d",
                            nmeaSvid(c, snap.svid[i]),
                            Math.max(0, Math.round(snap.elevation[i])),
                            Math.round(snap.azimuth[i]) % 360,
                            Math.round(snap.cn0[i])));
                }
                out.add(nmea(body.toString()));
            }
        }

        out.add(nmea(String.format(Locale.US,
                "GPRMC,%s,A,%s,%s,%s,%s,0.0,0.0,%s,,,A",
                time, nmeaLat, latDir, nmeaLng, lngDir, date)));
        out.add(nmea("GPVTG,0.0,T,,M,0.0,N,0.0,K,A"));

        if (DEBUG) Log.d(TAG, "createFakeNmeaSentences: " + out);
        return out.toArray(new String[0]);
    }

    private static final double NMEA_PDOP = 1.6;
    private static final double NMEA_HDOP = 1.0;
    private static final double NMEA_VDOP = 1.3;

    private static String nmeaTalker(int constellation) {
        switch (constellation) {
            case GnssStatus.CONSTELLATION_GLONASS: return "GL";
            case GnssStatus.CONSTELLATION_GALILEO: return "GA";
            case GnssStatus.CONSTELLATION_BEIDOU:  return "GB";
            default:                               return "GP";
        }
    }

    /** NMEA satellite ids: GLONASS slots are reported as 65-96, others as-is. */
    private static int nmeaSvid(int constellation, int svid) {
        return constellation == GnssStatus.CONSTELLATION_GLONASS ? svid + 64 : svid;
    }

    private static String nmea(String body) {
        return "$" + body + "*" + nmeaChecksum(body);
    }

    // ——— Private helpers: settings ———

    /**
     * The QS tile uses the same validity rules. Cell and Wi-Fi identifiers are also
     * protected for nonempty invalid input. A valid value has exactly two
     * comma-separated parts, both finite numbers, latitude in [-90, 90] and longitude in
     * [-180, 180]. Returns {lat, lng} or null if the value does not activate fake location.
     */
    public static double[] parseCoords(String raw) {
        if (raw == null) return null;
        String[] parts = raw.trim().split(",", -1);
        if (parts.length != 2) return null;
        try {
            double lat = Double.parseDouble(parts[0].trim());
            double lng = Double.parseDouble(parts[1].trim());
            if (!Double.isFinite(lat) || !Double.isFinite(lng)) return null;
            if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) return null;
            return new double[] {lat, lng};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Reads the coordinate setting (once); updates base coordinates. Returns active state. */
    private boolean readFromSettings() {
        ContentResolver cr = mContext.getContentResolver();
        String coords = Settings.Global.getString(cr, SETTINGS_KEY);
        double maxDrift = readMaxDrift();
        synchronized (mLock) {
            mMaxDriftM = maxDrift;
        }

        if (coords == null || coords.trim().isEmpty()) {
            return false;
        }
        double[] latLng = parseCoords(coords);
        if (latLng == null) {
            Log.w(TAG, "Invalid coordinates in Settings");
            return false;
        }
        double lat = latLng[0];
        double lng = latLng[1];

        synchronized (mLock) {
            mCoordsRaw = coords.trim();
            if (!mFakeActive || mBaseLat != lat || mBaseLng != lng) {
                mBaseLat = lat;
                mBaseLng = lng;
                resetModelLocked();
            }
        }
        return true;
    }

    private double readMaxDrift() {
        String s = Settings.Global.getString(mContext.getContentResolver(), MAX_DRIFT_KEY);
        if (TextUtils.isEmpty(s)) return DEFAULT_MAX_DRIFT_M;
        try {
            double v = Double.parseDouble(s.trim());
            if (!(v >= MIN_MAX_DRIFT_M)) return DEFAULT_MAX_DRIFT_M; // also rejects NaN
            return Math.min(v, MAX_MAX_DRIFT_M);
        } catch (NumberFormatException e) {
            return DEFAULT_MAX_DRIFT_M;
        }
    }

    // ——— Private helpers: position model ———

    private void resetModelLocked() {
        mLastStepNanos = 0;
        mDriftEastM = 0.0;
        mDriftNorthM = 0.0;
        mOutEastM = 0.0;
        mOutNorthM = 0.0;
        mAccDevM = 0.0;
        mNmeaSetting = null;
        mFixGeneration++;
        mSats = null;
        mSatSnapshot = null;
        mSatSnapshotSecond = Long.MIN_VALUE;
    }

    private double driftSigmaLocked() {
        return Math.min(DRIFT_SIGMA_M, mMaxDriftM / 4.0);
    }

    /** Advances the first-order Gauss-Markov drift by the elapsed time. */
    private void stepModelLocked() {
        long now = SystemClock.elapsedRealtimeNanos();
        double sigma = driftSigmaLocked();
        if (mLastStepNanos == 0) {
            // start from the stationary distribution
            mDriftEastM = sigma * mRandom.nextGaussian();
            mDriftNorthM = sigma * mRandom.nextGaussian();
            mAccDevM = ACC_SIGMA_M * mRandom.nextGaussian();
            mLastStepNanos = now;
        } else {
            long dtNanos = now - mLastStepNanos;
            if (dtNanos < MIN_STEP_NANOS) {
                return; // same fix: reuse the last output
            }
            mLastStepNanos = now;
            double dt = Math.min(dtNanos / 1e9, 3600.0);

            double a = Math.exp(-dt / DRIFT_TAU_S);
            double q = sigma * Math.sqrt(1.0 - a * a);
            mDriftEastM = a * mDriftEastM + q * mRandom.nextGaussian();
            mDriftNorthM = a * mDriftNorthM + q * mRandom.nextGaussian();

            // keep the internal state itself bounded (rare tail events)
            double r = Math.hypot(mDriftEastM, mDriftNorthM);
            if (r > mMaxDriftM) {
                double s = mMaxDriftM / r;
                mDriftEastM *= s;
                mDriftNorthM *= s;
            }

            double aa = Math.exp(-dt / ACC_TAU_S);
            mAccDevM = aa * mAccDevM
                    + ACC_SIGMA_M * Math.sqrt(1.0 - aa * aa) * mRandom.nextGaussian();
        }
        double white = Math.min(WHITE_NOISE_M, mMaxDriftM / 20.0);
        mOutEastM = mDriftEastM + white * mRandom.nextGaussian();
        mOutNorthM = mDriftNorthM + white * mRandom.nextGaussian();
    }

    /**
     * Smoothly compresses radius r so it never exceeds cap: identity below
     * SOFT_KNEE·cap, then an asymptotic tanh approach to cap (C¹-continuous,
     * no jumps).
     */
    private static double softCap(double r, double cap) {
        double knee = SOFT_KNEE * cap;
        if (r <= knee) return r;
        double span = cap - knee;
        return knee + span * Math.tanh((r - knee) / span);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    // ——— Private helpers: synthetic satellites ———

    private static final class FakeSat {
        int constellation;
        int svid;
        float carrierHz;
        double elMid, elAmp, elOmega, elPhase;
        double az0, azRate;
        double cn0Bias;
    }

    private static final class SatSnapshot {
        int[] constellation;
        int[] svid;
        float[] cn0;
        float[] elevation;
        float[] azimuth;
        float[] carrierHz;
        boolean[] used;
        int usedCount;
        int meanCn0;
        int maxCn0;
    }

    private void ensureSatsLocked() {
        if (mSats != null) return;
        int gps = 3 + mRandom.nextInt(2);   // 3-4
        int bds = 3 + mRandom.nextInt(3);   // 3-5
        int glo = 2 + mRandom.nextInt(2);   // 2-3
        int gal = 2 + mRandom.nextInt(2);   // 2-3  => 10-15, trimmed to <= 14
        int total = Math.min(14, gps + bds + glo + gal);
        FakeSat[] sats = new FakeSat[total];
        int idx = 0;
        idx = addSats(sats, idx, GnssStatus.CONSTELLATION_GPS, gps, 32);
        idx = addSats(sats, idx, GnssStatus.CONSTELLATION_BEIDOU, bds, 46);
        idx = addSats(sats, idx, GnssStatus.CONSTELLATION_GLONASS, glo, 24);
        addSats(sats, idx, GnssStatus.CONSTELLATION_GALILEO, gal, 36);
        mSats = sats;
        mSatEpochNanos = SystemClock.elapsedRealtimeNanos();
    }

    private int addSats(FakeSat[] out, int idx, int constellation, int n, int maxSvid) {
        Set<Integer> used = new HashSet<>();
        for (int i = 0; i < n && idx < out.length; i++) {
            int svid;
            do {
                svid = 1 + mRandom.nextInt(maxSvid);
            } while (!used.add(svid));
            FakeSat s = new FakeSat();
            s.constellation = constellation;
            s.svid = svid;
            switch (constellation) {
                case GnssStatus.CONSTELLATION_BEIDOU:
                    s.carrierHz = 1561.098e6f;
                    break;
                case GnssStatus.CONSTELLATION_GLONASS:
                    // L1 FDMA: 1602 MHz + k * 0.5625 MHz, k in [-7, 6]
                    s.carrierHz = (float) (1602.0e6 + (mRandom.nextInt(14) - 7) * 0.5625e6);
                    break;
                default: // GPS L1 / Galileo E1
                    s.carrierHz = 1575.42e6f;
                    break;
            }
            s.elAmp = 3.0 + mRandom.nextDouble() * 8.0;
            s.elMid = 12.0 + s.elAmp + mRandom.nextDouble() * (75.0 - 12.0 - s.elAmp);
            // a few hours per "period": real satellites move ~0.5 deg/min
            s.elOmega = 2.0 * Math.PI / (7200.0 + mRandom.nextDouble() * 14400.0);
            s.elPhase = mRandom.nextDouble() * 2.0 * Math.PI;
            s.az0 = mRandom.nextDouble() * 360.0;
            s.azRate = (0.002 + mRandom.nextDouble() * 0.006) * (mRandom.nextBoolean() ? 1 : -1);
            s.cn0Bias = mRandom.nextGaussian() * 2.0;
            out[idx++] = s;
        }
        return idx;
    }

    /** One snapshot per second so GnssStatus, Location extras and NMEA agree. */
    private SatSnapshot satSnapshotLocked() {
        ensureSatsLocked();
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        long second = nowNanos / 1_000_000_000L;
        if (mSatSnapshot != null && second == mSatSnapshotSecond) {
            return mSatSnapshot;
        }
        double t = (nowNanos - mSatEpochNanos) / 1e9;
        int n = mSats.length;
        SatSnapshot snap = new SatSnapshot();
        snap.constellation = new int[n];
        snap.svid = new int[n];
        snap.cn0 = new float[n];
        snap.elevation = new float[n];
        snap.azimuth = new float[n];
        snap.carrierHz = new float[n];
        snap.used = new boolean[n];
        for (int i = 0; i < n; i++) {
            FakeSat s = mSats[i];
            double el = s.elMid + s.elAmp * Math.sin(s.elOmega * t + s.elPhase);
            double az = (s.az0 + s.azRate * t) % 360.0;
            if (az < 0) az += 360.0;
            double cn0 = 18.0 + 0.33 * el + s.cn0Bias + 0.7 * mRandom.nextGaussian();
            cn0 = clamp(cn0, 12.0, 50.0);
            snap.constellation[i] = s.constellation;
            snap.svid[i] = s.svid;
            snap.elevation[i] = (float) el;
            snap.azimuth[i] = (float) az;
            snap.cn0[i] = (float) cn0;
            snap.carrierHz[i] = s.carrierHz;
            snap.used[i] = el >= 15.0 && cn0 >= 26.0;
        }
        // a fix needs at least 4 satellites: promote the strongest ones if necessary
        int usedCount = 0;
        for (boolean u : snap.used) if (u) usedCount++;
        while (usedCount < Math.min(4, n)) {
            int best = -1;
            for (int i = 0; i < n; i++) {
                if (!snap.used[i] && (best < 0 || snap.cn0[i] > snap.cn0[best])) best = i;
            }
            if (best < 0) break;
            snap.used[best] = true;
            usedCount++;
        }
        int maxCn0 = 0;
        double sumCn0 = 0;
        for (int i = 0; i < n; i++) {
            if (snap.used[i]) {
                sumCn0 += snap.cn0[i];
                if ((int) snap.cn0[i] > maxCn0) maxCn0 = (int) snap.cn0[i];
            }
        }
        snap.usedCount = usedCount;
        snap.maxCn0 = maxCn0;
        snap.meanCn0 = usedCount > 0 ? (int) (sumCn0 / usedCount) : 0;
        mSatSnapshot = snap;
        mSatSnapshotSecond = second;
        return snap;
    }

    // ——— Private helpers: scan-settings snapshot ———

    // SettingsState in this ROM persists a new row id on each effective change.
    // Reading both columns in one query also catches edits coalesced by observers.
    private static final class ScanRow {
        final long id;
        final String value;

        ScanRow(long id, String value) {
            this.id = id;
            this.value = value;
        }
    }

    private static ScanRow readScanRow(ContentResolver cr, String key) {
        try (Cursor cursor = cr.query(Settings.Global.getUriFor(key),
                new String[] {Settings.NameValueTable._ID, Settings.NameValueTable.VALUE},
                null, null, null)) {
            if (cursor == null) throw new IllegalStateException("Cannot read " + key);
            if (!cursor.moveToFirst()) return null;
            return new ScanRow(cursor.getLong(0), cursor.getString(1));
        }
    }

    @SuppressWarnings("deprecation")
    private static ScanRow readScanFlag(ContentResolver cr, String key, WifiManager wifi) {
        ScanRow row = readScanRow(cr, key);
        if (row == null || !("0".equals(row.value) || "1".equals(row.value))) return null;
        // Global is a compatibility mirror on Android 16. Never guess across a mismatch.
        if (wifi != null && wifi.isScanAlwaysAvailable() != "1".equals(row.value)) return null;
        return row;
    }

    private static ScanRow writeScanFlag(ContentResolver cr, String key, WifiManager wifi,
            boolean on) {
        if (wifi != null) {
            wifi.setScanAlwaysAvailable(on);
        } else if (!Settings.Global.putInt(cr, key, on ? 1 : 0)) {
            return null;
        }
        // A successful provider call need not mean the value was applied.
        ScanRow row = readScanFlag(cr, key, wifi);
        return row != null && (on ? "1" : "0").equals(row.value) ? row : null;
    }

    /** One independent scan preference. All methods run under mTransitionLock. */
    private final class ScanSetting {
        private final String mKey;
        private final String mBackupKey;
        private long mPendingId = -1;
        private long mDisabledId = -1;
        private int mRetries;

        ScanSetting(String key, String backupKey) {
            mKey = key;
            mBackupKey = backupKey;
        }

        void update(boolean active) {
            mHandler.removeCallbacks(mRetry);
            mRetries = 0;
            try {
                if (active) {
                    disable();
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Could not disable " + mKey, e);
                return;
            }
            finish(active);
        }

        private final Runnable mRetry = () -> {
            synchronized (mTransitionLock) {
                // Retry only confirmation/restoration, never another forced disable.
                finish(mFakeActive);
            }
        };

        private void finish(boolean active) {
            try {
                if (active ? confirmSnapshot() : restore()) return;
            } catch (RuntimeException e) {
                Log.w(TAG, "Could not update snapshot for " + mKey, e);
            }
            if (mRetries < 2) {
                mHandler.postDelayed(mRetry, ++mRetries * 1000L);
            } else {
                Log.w(TAG, "Leaving scan snapshot unchanged for " + mKey);
            }
        }

        private WifiManager wifiService() {
            if (!WIFI_SCAN_ALWAYS_KEY.equals(mKey)) return null;
            WifiManager wifi = mContext.getSystemService(WifiManager.class);
            if (wifi == null) throw new IllegalStateException("Wi-Fi service unavailable");
            return wifi;
        }

        private boolean matchesMode(ContentResolver cr, boolean active) {
            // A boot reset may have failed, or a new value may be awaiting its observer.
            Bundle result = cr.call(Settings.Global.CONTENT_URI, Settings.CALL_METHOD_GET_GLOBAL,
                    SETTINGS_KEY, null);
            if (result == null || !result.containsKey(Settings.NameValueTable.VALUE)) return false;
            String raw = result.getString(Settings.NameValueTable.VALUE);
            return active ? parseCoords(raw) != null : TextUtils.isEmpty(raw);
        }

        private ScanRow save(ContentResolver cr, String value) {
            if (!Settings.Global.putString(cr, mBackupKey, value)) return null;
            ScanRow saved = readScanRow(cr, mBackupKey);
            return saved != null && value.equals(saved.value) ? saved : null;
        }

        private void disable() {
            ContentResolver cr = mContext.getContentResolver();
            WifiManager wifi = wifiService();
            ScanRow before = readScanFlag(cr, mKey, wifi);
            if (before == null || !"1".equals(before.value)) return;
            // A pending backup alone must never authorize enabling after a restart.
            ScanRow staged = save(cr, "pending:1:" + before.id);
            if (staged == null || !matchesMode(cr, true)) return;
            ScanRow current = readScanFlag(cr, mKey, wifi);
            if (current == null || current.id != before.id) return;
            ScanRow off = writeScanFlag(cr, mKey, wifi, false);
            if (off == null) return;
            // In this ROM SettingsState allocates consecutive ids within Global. If
            // another write intervened, the observed 0 could be a later manual edit.
            if (off.id != staged.id + 1) {
                Log.w(TAG, "Cannot attribute scan setting change for " + mKey);
                return;
            }
            mPendingId = staged.id;
            mDisabledId = off.id;
        }

        private boolean confirmSnapshot() {
            if (mPendingId < 0) return true;
            ContentResolver cr = mContext.getContentResolver();
            ScanRow saved = readScanRow(cr, mBackupKey);
            if (saved == null || saved.id != mPendingId) return true;
            ScanRow current = readScanRow(cr, mKey);
            if (current == null || current.id != mDisabledId || !"0".equals(current.value)) {
                mPendingId = -1;
                return true;
            }
            if (save(cr, "1:" + mDisabledId) == null) return false;
            mPendingId = -1;
            return true;
        }

        private boolean restore() {
            ContentResolver cr = mContext.getContentResolver();
            ScanRow saved = readScanRow(cr, mBackupKey);
            if (saved == null || saved.value == null) return true;
            // Legacy bare integers cannot prove ownership. If finalizing a snapshot failed,
            // only the process that verified the actual change can use the staged backup.
            String expected = saved.id == mPendingId ? "1:" + mDisabledId : saved.value;
            if (!expected.matches("1:[0-9]+")) return true;
            WifiManager wifi = wifiService();
            if (!matchesMode(cr, false)) return false;
            ScanRow current = readScanFlag(cr, mKey, wifi);
            if (current == null) return false;
            if (expected.equals("1:" + current.id) && "0".equals(current.value)) {
                // Recheck after the Wi-Fi service call, which can block.
                ScanRow backup = readScanRow(cr, mBackupKey);
                if (backup == null || backup.id != saved.id) return true;
                ScanRow flag = readScanRow(cr, mKey);
                if (flag == null || flag.id != current.id) return false;
                if (writeScanFlag(cr, mKey, wifi, true) == null) return false;
            }
            // A changed row supersedes the snapshot. Never undo the user's new preference.
            ScanRow latest = readScanRow(cr, mBackupKey);
            if (latest == null || latest.id != saved.id) return true;
            if (cr.delete(Settings.Global.getUriFor(mBackupKey), null, null) != 1) return false;
            mPendingId = -1;
            return true;
        }
    }

    // ——— Private helpers: NMEA ———

    /** ddmm.mmmm with the minutes rounded first, so 59.99996' carries into the degrees. */
    private static String toNmeaLat(double decimalDegrees) {
        long tenThousandthsOfMinute = Math.round(Math.abs(decimalDegrees) * 600_000.0);
        long degrees = tenThousandthsOfMinute / 600_000L;
        double minutes = (tenThousandthsOfMinute % 600_000L) / 10_000.0;
        return String.format(Locale.US, "%02d%07.4f", degrees, minutes);
    }

    /** dddmm.mmmm with the minutes rounded first, so 59.99996' carries into the degrees. */
    private static String toNmeaLng(double decimalDegrees) {
        long tenThousandthsOfMinute = Math.round(Math.abs(decimalDegrees) * 600_000.0);
        long degrees = tenThousandthsOfMinute / 600_000L;
        double minutes = (tenThousandthsOfMinute % 600_000L) / 10_000.0;
        return String.format(Locale.US, "%03d%07.4f", degrees, minutes);
    }

    private static String nmeaChecksum(String body) {
        int cs = 0;
        for (char c : body.toCharArray()) {
            cs ^= (byte) c;
        }
        return String.format(Locale.US, "%02X", cs);
    }
}
