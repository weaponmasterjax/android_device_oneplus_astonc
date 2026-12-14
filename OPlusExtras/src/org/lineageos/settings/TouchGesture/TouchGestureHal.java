/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.touchgesture;

import android.content.Context;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

import vendor.oplus.hardware.touch.IOplusTouch;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Helper for programming screen-off gesture bitmasks via vendor.oplus.hardware.touch.IOplusTouch.
 */
public final class TouchGestureHal {

    private static final String TAG = "TouchGestureHal";
    private static final String SERVICE_NAME = IOplusTouch.DESCRIPTOR + "/default";

    private static final ExecutorService sExecutor = Executors.newSingleThreadExecutor();
    private static final Object sLock = new Object();
    private static IOplusTouch sService;

    private TouchGestureHal() {}

    public static boolean isDeclared() {
        try {
            return ServiceManager.isDeclared(SERVICE_NAME);
        } catch (Exception e) {
            Log.w(TAG, "Failed to query service declaration for " + SERVICE_NAME, e);
            return false;
        }
    }

    public static void syncFromSettingsAsync(Context context) {
        final Context appContext = context.getApplicationContext();
        sExecutor.execute(() -> {
            try {
                int desiredMask = TouchGestureConstants.computeManagedMask(appContext);
                applyManagedMask(desiredMask);
            } catch (Exception e) {
                Log.e(TAG, "Failed to sync touch gesture mask", e);
            }
        });
    }

    public static void restoreAsync(Context context) {
        syncFromSettingsAsync(context);
    }

    private static IOplusTouch getServiceLocked() {
        if (sService != null) {
            return sService;
        }
        IBinder binder = ServiceManager.waitForDeclaredService(SERVICE_NAME);
        if (binder == null) {
            Log.e(TAG, SERVICE_NAME + " is not declared");
            return null;
        }
        try {
            binder.linkToDeath(() -> {
                synchronized (sLock) {
                    Log.w(TAG, "IOplusTouch service died");
                    sService = null;
                }
            }, 0);
            sService = IOplusTouch.Stub.asInterface(binder);
            return sService;
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to linkToDeath on IOplusTouch", e);
            return null;
        }
    }

    private static void applyManagedMask(int desiredManagedMask) {
        synchronized (sLock) {
            for (int attempt = 0; attempt < 2; attempt++) {
                IOplusTouch service = getServiceLocked();
                if (service == null) {
                    return;
                }
                try {
                    String raw = service.touchReadNodeFile(
                            TouchGestureConstants.DEFAULT_TP_IC_ID,
                            TouchGestureConstants.DOUBLE_TAP_INDEP_NODE);
                    Integer currentMaskObj = parseHexMask(raw);
                    if (currentMaskObj == null) {
                        Log.e(TAG, "Refusing to update gesture mask; invalid node 21 read: " + raw);
                        return;
                    }
                    int currentMask = currentMaskObj;
                    int newMask = (currentMask & ~TouchGestureConstants.ALL_MANAGED_MASK)
                            | (desiredManagedMask & TouchGestureConstants.ALL_MANAGED_MASK);
                    if (newMask == currentMask) {
                        Log.d(TAG, "Gesture mask unchanged: 0x" + Integer.toHexString(currentMask));
                        return;
                    }

                    // Node 1 sets DOU_TAP (bit 1) when written "1", so write node 1 before node 21
                    // when enabling, and clear node 21 before disabling node 1 when mask is 0.
                    int res1;
                    int res2;
                    if (newMask != 0) {
                        res1 = service.touchWriteNodeFile(
                                TouchGestureConstants.DEFAULT_TP_IC_ID,
                                TouchGestureConstants.DOUBLE_TAP_ENABLE_NODE,
                                "1");
                        res2 = service.touchWriteNodeFile(
                                TouchGestureConstants.DEFAULT_TP_IC_ID,
                                TouchGestureConstants.DOUBLE_TAP_INDEP_NODE,
                                Integer.toString(newMask));
                    } else {
                        res1 = service.touchWriteNodeFile(
                                TouchGestureConstants.DEFAULT_TP_IC_ID,
                                TouchGestureConstants.DOUBLE_TAP_INDEP_NODE,
                                "0");
                        res2 = service.touchWriteNodeFile(
                                TouchGestureConstants.DEFAULT_TP_IC_ID,
                                TouchGestureConstants.DOUBLE_TAP_ENABLE_NODE,
                                "0");
                    }
                    if (res1 < 0 || res2 < 0) {
                        Log.w(TAG, "Touch gesture mask write returned error: res1=" + res1
                                + " res2=" + res2 + " mask=0x" + Integer.toHexString(newMask));
                    } else {
                        Log.d(TAG, "Updated gesture mask: current=0x"
                                + Integer.toHexString(currentMask)
                                + " new=0x" + Integer.toHexString(newMask));
                    }
                    return;
                } catch (RemoteException e) {
                    Log.w(TAG, "Failed to update touch gesture mask (attempt " + (attempt + 1)
                            + ")", e);
                    sService = null;
                }
            }
        }
    }

    private static Integer parseHexMask(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.startsWith("0x") || trimmed.startsWith("0X")) {
            trimmed = trimmed.substring(2);
        }
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            return (int) Long.parseLong(trimmed, 16);
        } catch (NumberFormatException e) {
            Log.w(TAG, "Unexpected node 21 value: " + raw, e);
            return null;
        }
    }
}
