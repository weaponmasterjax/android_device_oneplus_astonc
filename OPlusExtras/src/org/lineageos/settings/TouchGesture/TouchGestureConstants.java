/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.touchgesture;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.Resources;
import android.os.UserHandle;
import android.provider.Settings;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Shared constants, kernel bit definitions, and Settings.System helpers for screen-off gestures.
 */
public final class TouchGestureConstants {

    public static final String OPLUS_EXTRAS_PACKAGE = "org.lineageos.settings";
    public static final String FEATURE_TOUCH_GESTURE_PROXIMITY =
            "config_deviceSupportsTouchGestureProximity";

    // Kernel constants from touchpanel_common.h / OplusTouchConstants.h
    public static final int DEFAULT_TP_IC_ID = 0;
    public static final int DOUBLE_TAP_ENABLE_NODE = 1;
    public static final int DOUBLE_TAP_INDEP_NODE = 21;
    public static final int KEY_GESTURE_START = 246;

    // Action IDs (must match arrays.xml touch_gesture_action_values)
    public static final int ACTION_NONE = 0;
    public static final int ACTION_FLASHLIGHT = 1;
    public static final int ACTION_CAMERA = 2;
    public static final int ACTION_BROWSER = 3;
    public static final int ACTION_DIALER = 4;
    public static final int ACTION_EMAIL = 5;
    public static final int ACTION_MESSAGES = 6;
    public static final int ACTION_PLAY_PAUSE_MUSIC = 7;
    public static final int ACTION_PREVIOUS_TRACK = 8;
    public static final int ACTION_NEXT_TRACK = 9;
    public static final int ACTION_VOLUME_DOWN = 10;
    public static final int ACTION_VOLUME_UP = 11;
    public static final int ACTION_AMBIENT_DISPLAY = 12;
    public static final int ACTION_WAKE_DEVICE = 13;

    // Settings.System keys
    public static final String SETTING_GESTURE_PREFIX = "oplus_touch_gesture_";
    public static final String SETTING_MASTER_ENABLED = "oplus_touch_gesture_enabled";
    public static final String SETTING_HAPTIC_ENABLED = "oplus_touch_gesture_haptic";
    public static final String SETTING_PROXIMITY_ENABLED = "oplus_touch_gesture_proximity";

    // Preference keys
    public static final String PREF_MASTER = "touch_gesture_master";
    public static final String PREF_OPTIONS_CATEGORY = "touch_gesture_options";
    public static final String PREF_HAPTIC = "touch_gesture_haptic";
    public static final String PREF_PROXIMITY = "touch_gesture_proximity";
    public static final String PREF_GESTURES_CATEGORY = "touch_gesture_list";

    public enum Gesture {
        UP_VEE("gesture_up_vee", 2),
        DOWN_VEE("gesture_down_vee", 3),
        LEFT_VEE("gesture_left_vee", 4),
        RIGHT_VEE("gesture_right_vee", 5),
        CIRCLE("gesture_circle", 6),
        DOUBLE_SWIPE("gesture_double_swipe", 7),
        LEFT_TO_RIGHT("gesture_left_to_right", 8),
        RIGHT_TO_LEFT("gesture_right_to_left", 9),
        UP_TO_DOWN("gesture_up_to_down", 10),
        DOWN_TO_UP("gesture_down_to_up", 11),
        LETTER_M("gesture_letter_m", 12),
        LETTER_W("gesture_letter_w", 13),
        SINGLE_TAP("gesture_single_tap", 16);

        private final String mPrefKey;
        private final int mBitIndex;

        Gesture(String prefKey, int bitIndex) {
            mPrefKey = prefKey;
            mBitIndex = bitIndex;
        }

        public String getPrefKey() {
            return mPrefKey;
        }

        public int getBitIndex() {
            return mBitIndex;
        }

        public int getBitMask() {
            return 1 << mBitIndex;
        }

        public int getScanCode() {
            return KEY_GESTURE_START + mBitIndex;
        }

        public String getSettingKey() {
            return SETTING_GESTURE_PREFIX + mPrefKey;
        }
    }

    public static final int ALL_MANAGED_MASK;
    public static final int MIN_SCAN_CODE;
    public static final int MAX_SCAN_CODE;

    private static final Map<String, Gesture> BY_PREF_KEY;
    private static final Map<Integer, Gesture> BY_SCAN_CODE;

    static {
        int mask = 0;
        int minScan = Integer.MAX_VALUE;
        int maxScan = Integer.MIN_VALUE;
        Map<String, Gesture> byPref = new HashMap<>();
        Map<Integer, Gesture> byScan = new HashMap<>();
        for (Gesture g : Gesture.values()) {
            mask |= g.getBitMask();
            int scan = g.getScanCode();
            if (scan < minScan) minScan = scan;
            if (scan > maxScan) maxScan = scan;
            byPref.put(g.getPrefKey(), g);
            byScan.put(scan, g);
        }
        ALL_MANAGED_MASK = mask;
        MIN_SCAN_CODE = minScan;
        MAX_SCAN_CODE = maxScan;
        BY_PREF_KEY = Collections.unmodifiableMap(byPref);
        BY_SCAN_CODE = Collections.unmodifiableMap(byScan);
    }

    private TouchGestureConstants() {}

    public static Gesture fromPrefKey(String prefKey) {
        return BY_PREF_KEY.get(prefKey);
    }

    public static Gesture fromScanCode(int scanCode) {
        return BY_SCAN_CODE.get(scanCode);
    }

    public static boolean isMasterEnabled(Context context) {
        return Settings.System.getIntForUser(
                context.getContentResolver(),
                SETTING_MASTER_ENABLED,
                0,
                UserHandle.USER_CURRENT) != 0;
    }

    public static void setMasterEnabled(Context context, boolean enabled) {
        Settings.System.putIntForUser(
                context.getContentResolver(),
                SETTING_MASTER_ENABLED,
                enabled ? 1 : 0,
                UserHandle.USER_CURRENT);
    }

    public static boolean isHapticEnabled(Context context) {
        return Settings.System.getIntForUser(
                context.getContentResolver(),
                SETTING_HAPTIC_ENABLED,
                1,
                UserHandle.USER_CURRENT) != 0;
    }

    public static void setHapticEnabled(Context context, boolean enabled) {
        Settings.System.putIntForUser(
                context.getContentResolver(),
                SETTING_HAPTIC_ENABLED,
                enabled ? 1 : 0,
                UserHandle.USER_CURRENT);
    }

    public static boolean isProximityFeatureSupported(Context context) {
        try {
            Resources res = OPLUS_EXTRAS_PACKAGE.equals(context.getPackageName())
                    ? context.getResources()
                    : context.getPackageManager().getResourcesForApplication(OPLUS_EXTRAS_PACKAGE);
            int id = res.getIdentifier(FEATURE_TOUCH_GESTURE_PROXIMITY, "bool",
                    OPLUS_EXTRAS_PACKAGE);
            return id != 0 && res.getBoolean(id);
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isProximityEnabled(Context context) {
        return Settings.System.getIntForUser(
                context.getContentResolver(),
                SETTING_PROXIMITY_ENABLED,
                1,
                UserHandle.USER_CURRENT) != 0;
    }

    public static boolean setProximityEnabled(Context context, boolean enabled) {
        return Settings.System.putIntForUser(
                context.getContentResolver(),
                SETTING_PROXIMITY_ENABLED,
                enabled ? 1 : 0,
                UserHandle.USER_CURRENT);
    }

    public static int getGestureAction(Context context, Gesture gesture) {
        return Settings.System.getIntForUser(
                context.getContentResolver(),
                gesture.getSettingKey(),
                ACTION_NONE,
                UserHandle.USER_CURRENT);
    }

    public static void setGestureAction(Context context, Gesture gesture, int action) {
        Settings.System.putIntForUser(
                context.getContentResolver(),
                gesture.getSettingKey(),
                action,
                UserHandle.USER_CURRENT);
    }

    public static int computeManagedMask(Context context) {
        if (!isMasterEnabled(context)) {
            return 0;
        }
        ContentResolver cr = context.getContentResolver();
        int mask = 0;
        for (Gesture g : Gesture.values()) {
            int action = Settings.System.getIntForUser(
                    cr, g.getSettingKey(), ACTION_NONE, UserHandle.USER_CURRENT);
            if (action != ACTION_NONE) {
                mask |= g.getBitMask();
            }
        }
        return mask;
    }
}
