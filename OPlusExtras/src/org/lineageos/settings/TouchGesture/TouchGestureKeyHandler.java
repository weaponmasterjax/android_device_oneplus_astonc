/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.touchgesture;

import android.app.KeyguardManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.util.SparseIntArray;
import android.view.InputDevice;
import android.view.KeyEvent;

import androidx.annotation.Keep;

import com.android.internal.os.DeviceKeyHandler;

import org.lineageos.settings.touchgesture.TouchGestureConstants.Gesture;

/**
 * DeviceKeyHandler loaded by PhoneWindowManager in system_server to handle screen-off touch
 * gesture scan codes emitted by the oplus_touchscreen_v2 driver.
 *
 * NOTE: Instantiated with system_server's Context; must never reference OPlusExtras R.* resources.
 */
@Keep
public class TouchGestureKeyHandler implements DeviceKeyHandler {

    private static final String TAG = "TouchGestureKeyHandler";
    private static final String DOZE_PULSE_ACTION = "com.android.systemui.doze.pulse";
    private static final String SYSTEMUI_PACKAGE = "com.android.systemui";
    private static final long PROXIMITY_TIMEOUT_MS = 250L;
    private static final long WAKELOCK_TIMEOUT_MS = 1500L;

    private static final VibrationAttributes HARDWARE_VIBRATION_ATTRIBUTES =
            VibrationAttributes.createForUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK);
    private static final VibrationEffect GESTURE_VIBRATION_EFFECT =
            VibrationEffect.get(VibrationEffect.EFFECT_HEAVY_CLICK);

    private static final class GestureSettingsSnapshot {
        final boolean masterEnabled;
        final boolean hapticEnabled;
        final boolean proximityEnabled;
        final SparseIntArray scanCodeActions;

        GestureSettingsSnapshot(boolean masterEnabled, boolean hapticEnabled,
                boolean proximityEnabled, SparseIntArray scanCodeActions) {
            this.masterEnabled = masterEnabled;
            this.hapticEnabled = hapticEnabled;
            this.proximityEnabled = proximityEnabled;
            this.scanCodeActions = scanCodeActions;
        }
    }

    private final Context mContext;
    private final PowerManager mPowerManager;
    private final AudioManager mAudioManager;
    private final KeyguardManager mKeyguardManager;
    private final CameraManager mCameraManager;
    private final SensorManager mSensorManager;
    private final Sensor mProximitySensor;
    private final Vibrator mVibrator;
    private final PowerManager.WakeLock mGestureWakeLock;

    private final HandlerThread mHandlerThread;
    private final Handler mHandler;

    private volatile GestureSettingsSnapshot mSnapshot;

    private String mRearCameraId;
    private boolean mTorchEnabled;

    // Only accessed on mHandler
    private SensorEventListener mPendingProximityListener;
    private Runnable mPendingProximityTimeout;

    private final CameraManager.TorchCallback mTorchCallback = new CameraManager.TorchCallback() {
        @Override
        public void onTorchModeChanged(String cameraId, boolean enabled) {
            if (cameraId != null && cameraId.equals(mRearCameraId)) {
                mTorchEnabled = enabled;
            }
        }

        @Override
        public void onTorchModeUnavailable(String cameraId) {
            if (cameraId != null && cameraId.equals(mRearCameraId)) {
                mTorchEnabled = false;
            }
        }
    };

    public TouchGestureKeyHandler(Context context) {
        mContext = context;
        mPowerManager = context.getSystemService(PowerManager.class);
        mAudioManager = context.getSystemService(AudioManager.class);
        mKeyguardManager = context.getSystemService(KeyguardManager.class);
        mCameraManager = context.getSystemService(CameraManager.class);
        mSensorManager = context.getSystemService(SensorManager.class);
        mProximitySensor = mSensorManager != null
                ? mSensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
                : null;
        mVibrator = context.getSystemService(Vibrator.class);

        mGestureWakeLock = mPowerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG);
        mGestureWakeLock.setReferenceCounted(false);

        mHandlerThread = new HandlerThread("OPlusTouchGestureHandler");
        mHandlerThread.start();
        mHandler = new Handler(mHandlerThread.getLooper());

        reloadSettingsSnapshot();

        if (mCameraManager != null) {
            mHandler.post(() -> {
                mRearCameraId = findRearFlashCameraId();
                mCameraManager.registerTorchCallback(mTorchCallback, mHandler);
            });
        }

        ContentObserver observer = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                if (uri == null || uri.getLastPathSegment() == null
                        || uri.getLastPathSegment().startsWith(
                                TouchGestureConstants.SETTING_GESTURE_PREFIX)) {
                    reloadSettingsSnapshot();
                }
            }
        };
        mContext.getContentResolver().registerContentObserver(
                Settings.System.CONTENT_URI, true, observer, UserHandle.USER_ALL);

        IntentFilter userSwitchFilter = new IntentFilter(Intent.ACTION_USER_SWITCHED);
        mContext.registerReceiverAsUser(new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                reloadSettingsSnapshot();
            }
        }, UserHandle.ALL, userSwitchFilter, null, mHandler);
    }

    @Override
    public KeyEvent handleKeyEvent(KeyEvent event) {
        final int scanCode = event.getScanCode();
        if (scanCode < TouchGestureConstants.MIN_SCAN_CODE
                || scanCode > TouchGestureConstants.MAX_SCAN_CODE) {
            return event;
        }
        if (TouchGestureConstants.fromScanCode(scanCode) == null) {
            return event;
        }
        if (mPowerManager.isInteractive()) {
            return event;
        }
        final InputDevice device = event.getDevice();
        if (device == null || device.isExternal()
                || !device.supportsSource(InputDevice.SOURCE_TOUCHSCREEN)) {
            return event;
        }

        final int keyAction = event.getAction();
        if (keyAction == KeyEvent.ACTION_DOWN) {
            return null;
        }
        if (keyAction != KeyEvent.ACTION_UP) {
            return event;
        }

        final GestureSettingsSnapshot snapshot = mSnapshot;
        if (!snapshot.masterEnabled) {
            return null;
        }
        final int action = snapshot.scanCodeActions.get(
                scanCode, TouchGestureConstants.ACTION_NONE);
        if (action == TouchGestureConstants.ACTION_NONE) {
            return null;
        }

        mGestureWakeLock.acquire(WAKELOCK_TIMEOUT_MS);
        mHandler.post(() -> handleGestureOnWorker(action, snapshot));
        return null;
    }

    private void reloadSettingsSnapshot() {
        ContentResolver cr = mContext.getContentResolver();
        boolean master = Settings.System.getIntForUser(
                cr, TouchGestureConstants.SETTING_MASTER_ENABLED, 0, UserHandle.USER_CURRENT) != 0;
        boolean haptic = Settings.System.getIntForUser(
                cr, TouchGestureConstants.SETTING_HAPTIC_ENABLED, 1, UserHandle.USER_CURRENT) != 0;
        boolean proximity = Settings.System.getIntForUser(
                cr, TouchGestureConstants.SETTING_PROXIMITY_ENABLED, 1, UserHandle.USER_CURRENT) != 0;

        SparseIntArray actions = new SparseIntArray(Gesture.values().length);
        for (Gesture g : Gesture.values()) {
            int action = Settings.System.getIntForUser(
                    cr, g.getSettingKey(), TouchGestureConstants.ACTION_NONE,
                    UserHandle.USER_CURRENT);
            actions.put(g.getScanCode(), action);
        }
        mSnapshot = new GestureSettingsSnapshot(master, haptic, proximity, actions);
    }

    private void handleGestureOnWorker(int action, GestureSettingsSnapshot snapshot) {
        cancelPendingProximityCheck();

        if (!snapshot.proximityEnabled || mSensorManager == null || mProximitySensor == null) {
            try {
                executeAction(action, snapshot.hapticEnabled);
            } finally {
                releaseWakeLock();
            }
            return;
        }

        final boolean[] completed = new boolean[] { false };
        final Runnable timeoutRunnable = new Runnable() {
            @Override
            public void run() {
                if (completed[0]) {
                    return;
                }
                completed[0] = true;
                cancelPendingProximityCheck();
                try {
                    executeAction(action, snapshot.hapticEnabled);
                } finally {
                    releaseWakeLock();
                }
            }
        };

        final SensorEventListener listener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
                if (completed[0]) {
                    return;
                }
                completed[0] = true;
                cancelPendingProximityCheck();
                boolean covered = event.values != null && event.values.length > 0
                        && event.values[0] < mProximitySensor.getMaximumRange();
                try {
                    if (!covered) {
                        executeAction(action, snapshot.hapticEnabled);
                    } else {
                        Log.d(TAG, "Pocket check: proximity covered, ignoring gesture");
                    }
                } finally {
                    releaseWakeLock();
                }
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };

        mPendingProximityListener = listener;
        mPendingProximityTimeout = timeoutRunnable;
        boolean registered = mSensorManager.registerListener(
                listener, mProximitySensor, SensorManager.SENSOR_DELAY_FASTEST, mHandler);
        if (!registered) {
            completed[0] = true;
            mPendingProximityListener = null;
            mPendingProximityTimeout = null;
            try {
                executeAction(action, snapshot.hapticEnabled);
            } finally {
                releaseWakeLock();
            }
            return;
        }
        mHandler.postDelayed(timeoutRunnable, PROXIMITY_TIMEOUT_MS);
    }

    private void cancelPendingProximityCheck() {
        if (mPendingProximityTimeout != null) {
            mHandler.removeCallbacks(mPendingProximityTimeout);
            mPendingProximityTimeout = null;
        }
        if (mPendingProximityListener != null) {
            if (mSensorManager != null) {
                mSensorManager.unregisterListener(mPendingProximityListener);
            }
            mPendingProximityListener = null;
        }
    }

    private void releaseWakeLock() {
        if (mGestureWakeLock.isHeld()) {
            mGestureWakeLock.release();
        }
    }

    private void executeAction(int action, boolean hapticEnabled) {
        if (hapticEnabled && mVibrator != null && mVibrator.hasVibrator()) {
            mVibrator.vibrate(GESTURE_VIBRATION_EFFECT, HARDWARE_VIBRATION_ATTRIBUTES);
        }

        switch (action) {
            case TouchGestureConstants.ACTION_FLASHLIGHT:
                toggleFlashlight();
                break;
            case TouchGestureConstants.ACTION_CAMERA:
                launchCamera();
                break;
            case TouchGestureConstants.ACTION_BROWSER:
                launchCategoryApp(Intent.CATEGORY_APP_BROWSER);
                break;
            case TouchGestureConstants.ACTION_DIALER:
                wakeDevice();
                startActivitySafely(new Intent(Intent.ACTION_DIAL));
                break;
            case TouchGestureConstants.ACTION_EMAIL:
                launchCategoryApp(Intent.CATEGORY_APP_EMAIL);
                break;
            case TouchGestureConstants.ACTION_MESSAGES:
                launchCategoryApp(Intent.CATEGORY_APP_MESSAGING);
                break;
            case TouchGestureConstants.ACTION_PLAY_PAUSE_MUSIC:
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
                break;
            case TouchGestureConstants.ACTION_PREVIOUS_TRACK:
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                break;
            case TouchGestureConstants.ACTION_NEXT_TRACK:
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
                break;
            case TouchGestureConstants.ACTION_VOLUME_DOWN:
                adjustMusicVolume(AudioManager.ADJUST_LOWER);
                break;
            case TouchGestureConstants.ACTION_VOLUME_UP:
                adjustMusicVolume(AudioManager.ADJUST_RAISE);
                break;
            case TouchGestureConstants.ACTION_AMBIENT_DISPLAY:
                triggerAmbientPulse();
                break;
            case TouchGestureConstants.ACTION_WAKE_DEVICE:
                wakeDevice();
                break;
            default:
                break;
        }
    }

    private void toggleFlashlight() {
        if (mCameraManager == null) {
            return;
        }
        if (mRearCameraId == null) {
            mRearCameraId = findRearFlashCameraId();
        }
        if (mRearCameraId == null) {
            Log.w(TAG, "No rear camera with flash unit found");
            return;
        }
        try {
            mCameraManager.setTorchMode(mRearCameraId, !mTorchEnabled);
        } catch (CameraAccessException e) {
            Log.e(TAG, "Failed to toggle torch", e);
        }
    }

    private String findRearFlashCameraId() {
        if (mCameraManager == null) {
            return null;
        }
        try {
            for (String cameraId : mCameraManager.getCameraIdList()) {
                CameraCharacteristics chars = mCameraManager.getCameraCharacteristics(cameraId);
                Boolean hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash) && facing != null
                        && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    return cameraId;
                }
            }
        } catch (CameraAccessException e) {
            Log.e(TAG, "Failed to enumerate cameras", e);
        }
        return null;
    }

    private void launchCamera() {
        wakeDevice();
        boolean locked = mKeyguardManager != null && mKeyguardManager.isKeyguardLocked();
        String action = locked
                ? MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE
                : MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA;
        Intent intent = new Intent(action);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivitySafely(intent);
    }

    private void launchCategoryApp(String category) {
        wakeDevice();
        Intent intent = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, category);
        startActivitySafely(intent);
    }

    private void startActivitySafely(Intent intent) {
        if (intent == null) {
            return;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            mContext.startActivityAsUser(intent, UserHandle.CURRENT);
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "No activity found for intent: " + intent, e);
        } catch (Exception e) {
            Log.e(TAG, "Failed to start activity for intent: " + intent, e);
        }
    }

    private void dispatchMediaKey(int keyCode) {
        if (mAudioManager == null) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        mAudioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        mAudioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
    }

    private void adjustMusicVolume(int direction) {
        if (mAudioManager == null) {
            return;
        }
        mAudioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0);
    }

    private void triggerAmbientPulse() {
        Intent intent = new Intent(DOZE_PULSE_ACTION);
        intent.setPackage(SYSTEMUI_PACKAGE);
        mContext.sendBroadcastAsUser(intent, UserHandle.CURRENT);
    }

    private void wakeDevice() {
        mPowerManager.wakeUp(
                SystemClock.uptimeMillis(),
                PowerManager.WAKE_REASON_GESTURE,
                "oplus-touch-gesture");
    }
}
