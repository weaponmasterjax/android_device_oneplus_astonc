/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.touchgesture;

import android.content.Context;
import android.os.Bundle;

import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.TwoStatePreference;

import org.lineageos.settings.OPlusExtras;
import org.lineageos.settings.R;
import org.lineageos.settings.touchgesture.TouchGestureConstants.Gesture;

public class TouchGestureSettingsFragment extends PreferenceFragmentCompat
        implements Preference.OnPreferenceChangeListener {

    private TwoStatePreference mMasterSwitch;
    private TwoStatePreference mHapticSwitch;
    private TwoStatePreference mProximitySwitch;
    private PreferenceCategory mGesturesCategory;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        addPreferencesFromResource(R.xml.touch_gesture_settings);

        final Context context = requireContext();
        final boolean halAvailable = TouchGestureHal.isDeclared();
        final boolean proximitySupported = OPlusExtras.isFeatureSupported(
                context, R.bool.config_deviceSupportsTouchGestureProximity);

        mMasterSwitch = findPreference(TouchGestureConstants.PREF_MASTER);
        mHapticSwitch = findPreference(TouchGestureConstants.PREF_HAPTIC);
        mProximitySwitch = findPreference(TouchGestureConstants.PREF_PROXIMITY);
        mGesturesCategory = findPreference(TouchGestureConstants.PREF_GESTURES_CATEGORY);

        boolean masterEnabled = TouchGestureConstants.isMasterEnabled(context);

        if (mMasterSwitch != null) {
            mMasterSwitch.setEnabled(halAvailable);
            mMasterSwitch.setChecked(masterEnabled);
            if (!halAvailable) {
                mMasterSwitch.setSummary(R.string.touch_gesture_hal_unavailable);
            }
            mMasterSwitch.setOnPreferenceChangeListener(this);
        }

        if (mHapticSwitch != null) {
            mHapticSwitch.setChecked(TouchGestureConstants.isHapticEnabled(context));
            mHapticSwitch.setOnPreferenceChangeListener(this);
        }

        if (mProximitySwitch != null) {
            if (proximitySupported) {
                mProximitySwitch.setOnPreferenceChangeListener(this);
            } else {
                mProximitySwitch.setVisible(false);
            }
        }

        for (Gesture gesture : Gesture.values()) {
            ListPreference pref = findPreference(gesture.getPrefKey());
            if (pref == null) {
                continue;
            }
            int action = TouchGestureConstants.getGestureAction(context, gesture);
            pref.setValue(Integer.toString(action));
            pref.setOnPreferenceChangeListener(this);
        }

        updateCategoryEnabledState(halAvailable && masterEnabled);
    }

    @Override
    public void onResume() {
        super.onResume();
        // The same switch is also available in Settings > Display.
        if (mProximitySwitch != null && mProximitySwitch.isVisible()) {
            mProximitySwitch.setChecked(TouchGestureConstants.isProximityEnabled(requireContext()));
        }
    }

    @Override
    public boolean onPreferenceChange(Preference preference, Object newValue) {
        final Context context = requireContext();
        final String key = preference.getKey();

        if (TouchGestureConstants.PREF_MASTER.equals(key)) {
            boolean enabled = (Boolean) newValue;
            TouchGestureConstants.setMasterEnabled(context, enabled);
            updateCategoryEnabledState(enabled);
            TouchGestureHal.syncFromSettingsAsync(context);
            return true;
        }

        if (TouchGestureConstants.PREF_HAPTIC.equals(key)) {
            TouchGestureConstants.setHapticEnabled(context, (Boolean) newValue);
            return true;
        }

        if (TouchGestureConstants.PREF_PROXIMITY.equals(key)) {
            return TouchGestureProximityProvider.setChecked(context, (Boolean) newValue);
        }

        Gesture gesture = TouchGestureConstants.fromPrefKey(key);
        if (gesture != null) {
            int action = Integer.parseInt((String) newValue);
            TouchGestureConstants.setGestureAction(context, gesture, action);
            TouchGestureHal.syncFromSettingsAsync(context);
            return true;
        }

        return false;
    }

    private void updateCategoryEnabledState(boolean enabled) {
        // Pocket check also protects system double tap to wake, even when gestures are off.
        if (mHapticSwitch != null) {
            mHapticSwitch.setEnabled(enabled);
        }
        if (mGesturesCategory != null) {
            mGesturesCategory.setEnabled(enabled);
        }
    }
}
