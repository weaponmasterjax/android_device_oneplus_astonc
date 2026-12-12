/*
 * Copyright (C) 2016 The OmniROM Project
 *               2022 The Evolution X Project
 * SPDX-License-Identifier: GPL-2.0-or-later
 */

package org.lineageos.settings;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.UserHandle;
import android.provider.Settings;
import androidx.preference.PreferenceManager;

import org.lineageos.settings.colorspace.ColorSpaceUtils;
import org.lineageos.settings.FileUtils;
import org.lineageos.settings.modeswitch.*;
import org.lineageos.settings.preferences.*;
import org.lineageos.settings.refreshrate.RefreshUtils;
import org.lineageos.settings.memc.MemcUtils;
import org.lineageos.settings.services.FPSInfoService;
import org.lineageos.settings.touchgesture.TouchGestureHal;
import org.lineageos.settings.touchgesture.TouchGestureProximityProvider;

public class Startup extends BroadcastReceiver {

    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(final Context context, final Intent bootintent) {

        AdrenoBoostPreference.restore(context);
        ColorSpaceUtils.startService(context);
        OPlusExtras.restoreSliderStates(context);
        RefreshUtils.startService(context);
        MemcUtils.startService(context);
        TouchGestureHal.restoreAsync(context);
        VibratorStrengthPreference.restore(context);

        final boolean touchProximitySupported = OPlusExtras.isFeatureSupported(
                context, R.bool.config_deviceSupportsTouchGestureProximity);
        context.getPackageManager().setComponentEnabledSetting(
                new ComponentName(context, TouchGestureProximityProvider.class),
                touchProximitySupported
                        ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                        : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP);

        // Enable ASCP PocketService by default when supported and unset, since Settings has no UI toggle.
        if (context.getResources().getBoolean(
                com.android.internal.R.bool.config_pocketModeSupported)
                && Settings.System.getIntForUser(context.getContentResolver(),
                        Settings.System.POCKET_JUDGE, -1, UserHandle.USER_CURRENT) == -1) {
            Settings.System.putIntForUser(context.getContentResolver(),
                    Settings.System.POCKET_JUDGE, 1, UserHandle.USER_CURRENT);
        }

        boolean enabled = false;
        SharedPreferences sharedPrefs = PreferenceManager.getDefaultSharedPreferences(context);
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_DC_SWITCH, false);
        if (enabled) {
            restore(DCModeSwitch.getFile(context), enabled);
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_FPS_INFO, false);
        if (enabled) {
            context.startService(new Intent(context, FPSInfoService.class));
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_FSYNC_SWITCH, true);
        if (enabled) {
            restore(FSyncModeSwitch.getFile(context), "1");
        } else {
            restore(FSyncModeSwitch.getFile(context), "0");
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_POWERSHARE_SWITCH, false);
        if (enabled) {
            restore(PowerShareModeSwitch.getFile(context), enabled);
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_QUIET_MODE_SWITCH, false);
        if (enabled) {
            restore(QuietModeSwitch.getFile(context), enabled);
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_GAME_SWITCH, false);
        if (enabled) {
            restore(GameModeSwitch.getFile(context), enabled);
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_TP_EDGE_LIMIT_SWITCH, false);
        if (enabled) {
            restore(TPEdgeLimitModeSwitch.getFile(context), enabled);
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_POWER_EFFICIENT_WQ_SWITCH, false);
        if (enabled) {
            restore(PowerEfficientWorkqueueModeSwitch.getFile(context), enabled);
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_TOUCHBOOST_SWITCH, false);
        if (enabled) {
            restore(TouchBoostModeSwitch.getFile(context), enabled);
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_OTG_SWITCH, false);
        if (enabled) {
            restore(OTGModeSwitch.getFile(context), enabled);
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_LTPO_ADAPTIVE_REFRESH_SWITCH, true);
        if (enabled) {
            restore(LTPOAdaptiveRefreshSwitch.getFile(context), enabled);
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_AOD_BRIGHTNESS_SWITCH, false);
        if (enabled) {
            restore(org.lineageos.settings.modeswitch.AODBrightnessSwitch.getFile(context), enabled);
        }
        enabled = sharedPrefs.getBoolean(OPlusExtras.KEY_USB2_SWITCH, false);
        if (enabled) {
            restore(USB2FastChargeModeSwitch.getFile(context), enabled);
        }
    }

    private void restore(String file, boolean enabled) {
        if (file == null) {
            return;
        }
        if (enabled) {
            FileUtils.writeValue(file, "1");
        }
    }

    private void restore(String file, String value) {
        if (file == null) {
            return;
        }
        FileUtils.writeValue(file, value);
    }
}
