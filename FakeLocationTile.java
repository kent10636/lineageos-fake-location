/*
 * Copyright (C) 2024 LineageOS Project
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

package com.android.systemui.qs.tiles;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.text.TextUtils;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.annotation.Nullable;

import com.android.internal.logging.MetricsLogger;
import com.android.internal.logging.nano.MetricsProto.MetricsEvent;
import com.android.systemui.animation.Expandable;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.plugins.FalsingManager;
import com.android.systemui.plugins.qs.QSTile.BooleanState;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.qs.QSHost;
import com.android.systemui.qs.QsEventLogger;
import com.android.systemui.qs.logging.QSLogger;
import com.android.systemui.qs.tileimpl.QSTileImpl;
import com.android.systemui.res.R;

import javax.inject.Inject;

/**
 * Quick Settings tile for FakeLocation - allows setting spoofed GPS coordinates.
 */
public class FakeLocationTile extends QSTileImpl<BooleanState> {

    public static final String TILE_SPEC = "fake_location";

    private static final String FAKE_LOCATION_COORDS_KEY = "fake_location_coords";

    @Inject
    public FakeLocationTile(
            QSHost host,
            QsEventLogger uiEventLogger,
            @Background Looper backgroundLooper,
            @Main Handler mainHandler,
            FalsingManager falsingManager,
            MetricsLogger metricsLogger,
            StatusBarStateController statusBarStateController,
            ActivityStarter activityStarter,
            QSLogger qsLogger
    ) {
        super(host, uiEventLogger, backgroundLooper, mainHandler, falsingManager, metricsLogger,
                statusBarStateController, activityStarter, qsLogger);
    }

    @Override
    public BooleanState newTileState() {
        return new BooleanState();
    }

    @Override
    public void handleClick(@Nullable Expandable expandable) {
        if (mState.value) {
            // Active: clear coords to deactivate
            Settings.Global.putString(mContext.getContentResolver(),
                    FAKE_LOCATION_COORDS_KEY, null);
            refreshState();
        } else {
            // Inactive: show dialog to set coords
            showCoordsDialog();
        }
    }

    @Override
    protected void handleLongClick(@Nullable Expandable expandable) {
        // Always show dialog to set or modify coords
        showCoordsDialog();
    }

    @Override
    protected void handleUpdateState(BooleanState state, Object arg) {
        String coords = Settings.Global.getString(mContext.getContentResolver(),
                FAKE_LOCATION_COORDS_KEY);
        boolean active = !TextUtils.isEmpty(coords);
        state.value = active;
        state.label = mContext.getString(R.string.quick_settings_fake_location_label);
        state.icon = maybeLoadResourceIcon(R.drawable.ic_fake_location);
        if (active) {
            state.state = Tile.STATE_ACTIVE;
            state.secondaryLabel = coords;
        } else {
            state.state = Tile.STATE_INACTIVE;
            state.secondaryLabel = mContext.getString(R.string.quick_settings_fake_location_off);
        }
        state.contentDescription = state.label;
    }

    @Override
    public int getMetricsCategory() {
        return MetricsEvent.VIEW_UNKNOWN;
    }

    @Override
    public Intent getLongClickIntent() {
        return null;
    }

    @Override
    public CharSequence getTileLabel() {
        return mContext.getString(R.string.quick_settings_fake_location_label);
    }

    private void showCoordsDialog() {
        mUiHandler.post(() -> {
            final EditText editText = new EditText(mContext);
            editText.setHint(mContext.getString(R.string.fake_location_input_hint));
            String current = Settings.Global.getString(mContext.getContentResolver(),
                    FAKE_LOCATION_COORDS_KEY);
            if (!TextUtils.isEmpty(current)) {
                editText.setText(current);
            }

            LinearLayout layout = new LinearLayout(mContext);
            layout.setPadding(48, 24, 48, 24);
            layout.addView(editText);

            AlertDialog dialog = new AlertDialog.Builder(mContext)
                    .setTitle(mContext.getString(R.string.fake_location_dialog_title))
                    .setView(layout)
                    .setPositiveButton(android.R.string.ok, null)
                    .setNegativeButton(android.R.string.cancel, null)
                    .create();

            dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_STATUS_BAR_ADDITIONAL);
            dialog.show();

            // Override positive button to allow inline validation
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
                String input = editText.getText().toString().trim();
                String error = validateCoordsRaw(input);
                if (error != null) {
                    String msg = getErrorMessage(error);
                    editText.setError(msg);
                } else {
                    Settings.Global.putString(mContext.getContentResolver(),
                            FAKE_LOCATION_COORDS_KEY, input);
                    refreshState();
                    dialog.dismiss();
                }
            });
        });
    }

    private String getErrorMessage(String errorCode) {
        switch (errorCode) {
            case "empty":
                return mContext.getString(R.string.fake_location_error_empty);
            case "format":
                return mContext.getString(R.string.fake_location_error_format);
            case "number":
                return mContext.getString(R.string.fake_location_error_number);
            case "lat":
                return mContext.getString(R.string.fake_location_error_lat);
            case "lng":
                return mContext.getString(R.string.fake_location_error_lng);
            default:
                return errorCode;
        }
    }

    @Nullable
    static String validateCoordsRaw(String input) {
        if (TextUtils.isEmpty(input)) return "empty";
        String[] parts = input.split(",");
        if (parts.length != 2) return "format";
        double lat, lng;
        try { lat = Double.parseDouble(parts[0].trim()); }
        catch (NumberFormatException e) { return "number"; }
        try { lng = Double.parseDouble(parts[1].trim()); }
        catch (NumberFormatException e) { return "number"; }
        if (lat < -90.0 || lat > 90.0) return "lat";
        if (lng < -180.0 || lng > 180.0) return "lng";
        return null;
    }
}
