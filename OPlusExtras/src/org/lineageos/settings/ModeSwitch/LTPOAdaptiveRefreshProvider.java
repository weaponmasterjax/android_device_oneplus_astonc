/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.modeswitch;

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

/** Exposes the LTPO and adaptive refresh rate switch in Settings > Display. */
public final class LTPOAdaptiveRefreshProvider extends EntriesProvider {
    private static final String AUTHORITY = "org.lineageos.settings.ltpo";
    private static final String GROUP_KEY = "category_other";
    // Place alongside screen_refresh_rate in display_settings.xml.
    private static final int REFRESH_RATE_ORDER = 4;

    private static final Uri CHECKED_URI = new Uri.Builder()
            .scheme(ContentResolver.SCHEME_CONTENT)
            .authority(AUTHORITY)
            .appendPath(METHOD_IS_CHECKED)
            .appendPath(OPlusExtras.KEY_LTPO_ADAPTIVE_REFRESH_SWITCH)
            .build();

    @Override
    protected List<? extends EntryController> createEntryControllers() {
        return List.of(new LTPOController());
    }

    @Override
    public Bundle call(String method, String uriString, Bundle extras) {
        final Context context = getContext();
        if (context != null && !LTPOAdaptiveRefreshSwitch.isSupported(context)) {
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

    static void notifyChange(Context context) {
        if (context != null) {
            context.getContentResolver().notifyChange(CHECKED_URI, null);
        }
    }

    private final class LTPOController extends EntryController implements ProviderSwitch {
        @Override
        public String getKey() {
            return OPlusExtras.KEY_LTPO_ADAPTIVE_REFRESH_SWITCH;
        }

        @Override
        protected MetaData getMetaData() {
            return new MetaData(CategoryKey.CATEGORY_DISPLAY) {
                @Override
                protected Bundle build() {
                    Bundle data = super.build();
                    data.putString(TileUtils.META_DATA_PREFERENCE_GROUP_KEY, GROUP_KEY);
                    return data;
                }
            }.setOrder(REFRESH_RATE_ORDER)
                    .setTitle(R.string.ltpo_title)
                    .setSummary(R.string.ltpo_summary);
        }

        @Override
        public boolean isSwitchChecked() {
            return LTPOAdaptiveRefreshSwitch.isCurrentlyEnabled(getContext());
        }

        @Override
        public boolean onSwitchCheckedChanged(boolean checked) {
            return LTPOAdaptiveRefreshSwitch.setEnabled(getContext(), checked);
        }

        @Override
        public String getSwitchErrorMessage(boolean attemptedChecked) {
            return getContext().getString(R.string.ltpo_error);
        }
    }
}
