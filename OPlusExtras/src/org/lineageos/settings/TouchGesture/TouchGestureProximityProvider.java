/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.touchgesture;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

import com.android.settingslib.drawer.CategoryKey;
import com.android.settingslib.drawer.EntriesProvider;
import com.android.settingslib.drawer.EntryController;
import com.android.settingslib.drawer.ProviderSwitch;
import com.android.settingslib.drawer.TileUtils;

import org.lineageos.settings.OPlusExtras;
import org.lineageos.settings.R;

import java.util.ArrayList;
import java.util.List;

/** Exposes the screen-off proximity switch in Settings > Display. */
public final class TouchGestureProximityProvider extends EntriesProvider {
    // Match tap_to_wake in display_settings.xml. AndroidX sorts equal orders by title.
    private static final int TAP_TO_WAKE_ORDER = 11;
    private static final Uri CHECKED_URI = new Uri.Builder()
            .scheme(ContentResolver.SCHEME_CONTENT)
            .authority("org.lineageos.settings.touchgesture.proximity")
            .appendPath(METHOD_IS_CHECKED)
            .appendPath(TouchGestureConstants.SETTING_PROXIMITY_ENABLED)
            .build();

    @Override
    protected List<? extends EntryController> createEntryControllers() {
        return List.of(new ProximityController());
    }

    @Override
    public Bundle call(String method, String uriString, Bundle extras) {
        final Context context = getContext();
        if (context != null && !OPlusExtras.isFeatureSupported(
                context, R.bool.config_deviceSupportsTouchGestureProximity)) {
            if (METHOD_GET_ENTRY_DATA.equals(method) || METHOD_GET_SWITCH_DATA.equals(method)) {
                Bundle empty = new Bundle();
                empty.putParcelableArrayList(EXTRA_ENTRY_DATA, new ArrayList<>());
                empty.putParcelableArrayList(EXTRA_SWITCH_DATA, new ArrayList<>());
                return empty;
            }
            return null;
        }
        return super.call(method, uriString, extras);
    }

    static boolean setChecked(Context context, boolean checked) {
        if (!TouchGestureConstants.setProximityEnabled(context, checked)) {
            return false;
        }
        context.getContentResolver().notifyChange(CHECKED_URI, null);
        return true;
    }

    private final class ProximityController extends EntryController implements ProviderSwitch {
        @Override
        public String getKey() {
            return TouchGestureConstants.SETTING_PROXIMITY_ENABLED;
        }

        @Override
        protected MetaData getMetaData() {
            return new MetaData(CategoryKey.CATEGORY_DISPLAY) {
                @Override
                protected Bundle build() {
                    Bundle data = super.build();
                    data.putString(TileUtils.META_DATA_PREFERENCE_GROUP_KEY, "category_other");
                    return data;
                }
            }.setOrder(TAP_TO_WAKE_ORDER)
                    .setTitle(R.string.touch_gesture_proximity_title)
                    .setSummary(R.string.touch_gesture_proximity_summary);
        }

        @Override
        public boolean isSwitchChecked() {
            return TouchGestureConstants.isProximityEnabled(getContext());
        }

        @Override
        public boolean onSwitchCheckedChanged(boolean checked) {
            return setChecked(getContext(), checked);
        }

        @Override
        public String getSwitchErrorMessage(boolean attemptedChecked) {
            return getContext().getString(R.string.touch_gesture_proximity_error);
        }
    }
}
