/*
 * Copyright (C) 2024
 * SPDX-License-Identifier: GPL-2.0-or-later
 */

package org.lineageos.settings.modeswitch;

import android.content.Context;
import android.util.Log;

import androidx.preference.Preference;
import androidx.preference.Preference.OnPreferenceChangeListener;
import androidx.preference.PreferenceManager;

import org.lineageos.settings.FileUtils;
import org.lineageos.settings.OPlusExtras;
import org.lineageos.settings.R;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class LTPOAdaptiveRefreshSwitch implements OnPreferenceChangeListener {

    private static final String TAG = "LTPOAdaptiveRefreshSwitch";
    private static final int NODE = R.string.node_ltpo_switch;
    private static final int ADFR_GLOBAL_BIT = 0x1;
    private static final int DEFAULT_CONFIG_FALLBACK = 0xe51;

    public static String getFile(Context context) {
        if (context == null) {
            return null;
        }
        String file = context.getResources().getString(NODE);
        if (FileUtils.fileWritable(file)) {
            return file;
        }
        return null;
    }

    public static boolean isSupported(Context context) {
        return getFile(context) != null;
    }

    public static boolean isCurrentlyEnabled(Context context) {
        Integer config = readConfig(getFile(context));
        return config != null && (config & ADFR_GLOBAL_BIT) != 0;
    }

    public static synchronized boolean setEnabled(Context context, boolean enabled) {
        if (!applyEnabled(context, enabled)) {
            return false;
        }
        PreferenceManager.getDefaultSharedPreferences(context)
                .edit()
                .putBoolean(OPlusExtras.KEY_LTPO_ADAPTIVE_REFRESH_SWITCH, enabled)
                .apply();
        LTPOAdaptiveRefreshProvider.notifyChange(context);
        return true;
    }

    public static synchronized boolean restore(Context context, boolean enabled) {
        if (!applyEnabled(context, enabled)) {
            return false;
        }
        LTPOAdaptiveRefreshProvider.notifyChange(context);
        return true;
    }

    private static boolean applyEnabled(Context context, boolean enabled) {
        String file = getFile(context);
        if (file == null) {
            return false;
        }
        Integer current = readConfig(file);
        int baseConfig = current != null ? current : DEFAULT_CONFIG_FALLBACK;
        int targetConfig = enabled ? (baseConfig | ADFR_GLOBAL_BIT) : (baseConfig & ~ADFR_GLOBAL_BIT);
        if (current != null && current == targetConfig) {
            return true;
        }
        if (!writeValue(file, "0x" + Integer.toHexString(targetConfig))) {
            return false;
        }
        // oplus_adfr_set_config_attr returns count even when rejecting invalid/secondary writes;
        // read back to confirm BIT(0) actually transitioned.
        Integer updated = readConfig(file);
        if (updated == null || ((updated & ADFR_GLOBAL_BIT) != 0) != enabled) {
            Log.w(TAG, "adfr_config write did not take effect: expected="
                    + enabled + " actual=" + (updated == null ? "null"
                    : "0x" + Integer.toHexString(updated)));
            return false;
        }
        return true;
    }

    private static Integer readConfig(String file) {
        if (file == null) {
            return null;
        }
        String value = FileUtils.readLine(file);
        if (value == null) {
            return null;
        }
        try {
            return Long.decode(value.trim()).intValue();
        } catch (NumberFormatException e) {
            Log.w(TAG, "Unexpected adfr_config value: " + value, e);
            return null;
        }
    }

    private static boolean writeValue(String filename, String value) {
        try (FileOutputStream fos = new FileOutputStream(new File(filename))) {
            fos.write(value.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            return true;
        } catch (IOException e) {
            Log.e(TAG, "Failed to write " + value + " to " + filename, e);
            return false;
        }
    }

    @Override
    public boolean onPreferenceChange(Preference preference, Object newValue) {
        return setEnabled(preference.getContext(), (Boolean) newValue);
    }
}
