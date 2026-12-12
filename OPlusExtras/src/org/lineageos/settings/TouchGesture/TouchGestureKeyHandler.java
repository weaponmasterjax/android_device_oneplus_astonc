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
    private static final int SCAN_CODE_WAKEUP = 143; // Linux KEY_WAKEUP (DOU_TAP)
    private static final String POCKET_SENSOR_TYPE = "qti.sensor.pocket";
    private static final float POCKET_THRESHOLD = 0.5f; // Match SystemUI's proximity_sensor_threshold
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
        final boolean doubleTapToDoze;
        final SparseIntArray scanCodeActions;

        GestureSettingsSnapshot(boolean masterEnabled, boolean hapticEnabled,
                boolean proximityEnabled, boolean doubleTapToDoze, SparseIntArray scanCodeActions) {
            this.masterEnabled = masterEnabled;
            this.hapticEnabled = hapticEnabled;
            this.proximityEnabled = proximityEnabled;
            this.doubleTapToDoze = doubleTapToDoze;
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
    private final Sensor mPocketSensor;
    private final Vibrator mVibrator;
    private final PowerManager.WakeLock mGestureWakeLock;
    private final boolean mProximitySupported;

    private final HandlerThread mHandlerThread;
    private final Handler mHandler;

    private volatile GestureSettingsSnapshot mSnapshot;

    private String mRearCameraId;
    private boolean mTorchEnabled;

    // Only accessed on mHandler
    private ProximityCheck mPendingCheck;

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
        mProximitySupported = TouchGestureConstants.isProximityFeatureSupported(context);
        mSensorManager = mProximitySupported ? context.getSystemService(SensorManager.class) : null;
        mProximitySensor = mSensorManager != null
                ? mSensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
                : null;
        mPocketSensor = mProximitySupported ? findPocketSensor() : null;
        mVibrator = context.getSystemService(Vibrator.class);

        // Each queued gesture holds one reference until completion or cancellation.
        mGestureWakeLock = mPowerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG);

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
                String key = uri == null ? null : uri.getLastPathSegment();
                if (key == null || key.startsWith(TouchGestureConstants.SETTING_GESTURE_PREFIX)
                        || Settings.System.DOZE_TRIGGER_DOUBLETAP.equals(key)
                        || Settings.Secure.DOUBLE_TAP_TO_WAKE.equals(key)) {
                    reloadSettingsSnapshot();
                }
            }
        };
        mContext.getContentResolver().registerContentObserver(
                Settings.System.CONTENT_URI, true, observer, UserHandle.USER_ALL);

        if (mProximitySupported) {
            mContext.getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(Settings.Secure.DOUBLE_TAP_TO_WAKE), false,
                    observer, UserHandle.USER_ALL);
        }

        IntentFilter userSwitchFilter = new IntentFilter(Intent.ACTION_USER_SWITCHED);
        mContext.registerReceiverAsUser(new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (mPendingCheck != null) {
                    mPendingCheck.finish(false);
                }
                reloadSettingsSnapshot();
            }
        }, UserHandle.ALL, userSwitchFilter, null, mHandler);
    }

    private Sensor findPocketSensor() {
        if (mSensorManager != null) {
            for (Sensor sensor : mSensorManager.getSensorList(Sensor.TYPE_ALL)) {
                if (POCKET_SENSOR_TYPE.equals(sensor.getStringType())) {
                    return sensor;
                }
            }
        }
        return null;
    }

    @Override
    public KeyEvent handleKeyEvent(KeyEvent event) {
        final int scanCode = event.getScanCode();
        final boolean doubleTap = scanCode == SCAN_CODE_WAKEUP
                && event.getKeyCode() == KeyEvent.KEYCODE_WAKEUP;
        if (!doubleTap && (scanCode < TouchGestureConstants.MIN_SCAN_CODE
                || scanCode > TouchGestureConstants.MAX_SCAN_CODE
                || TouchGestureConstants.fromScanCode(scanCode) == null)) {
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

        final GestureSettingsSnapshot snapshot = mSnapshot;
        // Let PhoneWindowManager route double-tap to native wakeup / SystemUI when OPlusExtras
        // proximity protection is disabled or double-tap-to-doze handles it in SystemUI.
        if (doubleTap && (!mProximitySupported || snapshot.doubleTapToDoze
                || !snapshot.proximityEnabled
                || (mPocketSensor == null && mProximitySensor == null))) {
            return event;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            return null;
        }
        if (event.getAction() != KeyEvent.ACTION_UP) {
            return event;
        }
        if (event.isCanceled()) {
            return null;
        }

        if (doubleTap) {
            // The system controls DOU_TAP independently of the drawing gesture switch.
            // Preserve the original event time so a later sleep wins over a delayed sample.
            final long eventTime = event.getEventTime();
            postGesture(() -> {
                if (!mPowerManager.isInteractive()) {
                    mPowerManager.wakeUp(eventTime, PowerManager.WAKE_REASON_WAKE_KEY,
                            "oplus-double-tap");
                }
            }, mPocketSensor, mProximitySensor);
            return null;
        }
        if (!snapshot.masterEnabled) {
            return null;
        }
        final int action = snapshot.scanCodeActions.get(
                scanCode, TouchGestureConstants.ACTION_NONE);
        if (action == TouchGestureConstants.ACTION_NONE) {
            return null;
        }

        postGesture(() -> executeAction(action, snapshot.hapticEnabled), null,
                snapshot.proximityEnabled ? mProximitySensor : null);
        return null;
    }

    private void reloadSettingsSnapshot() {
        ContentResolver cr = mContext.getContentResolver();
        boolean master = Settings.System.getIntForUser(
                cr, TouchGestureConstants.SETTING_MASTER_ENABLED, 0, UserHandle.USER_CURRENT) != 0;
        boolean haptic = Settings.System.getIntForUser(
                cr, TouchGestureConstants.SETTING_HAPTIC_ENABLED, 1, UserHandle.USER_CURRENT) != 0;
        boolean proximity = mProximitySupported && Settings.System.getIntForUser(
                cr, TouchGestureConstants.SETTING_PROXIMITY_ENABLED, 1, UserHandle.USER_CURRENT) != 0;

        SparseIntArray actions = new SparseIntArray(Gesture.values().length);
        for (Gesture g : Gesture.values()) {
            int action = Settings.System.getIntForUser(
                    cr, g.getSettingKey(), TouchGestureConstants.ACTION_NONE,
                    UserHandle.USER_CURRENT);
            actions.put(g.getScanCode(), action);
        }
        // Mirror PhoneWindowManager's KEYCODE_WAKEUP branch without reading settings on input.
        boolean doubleTapToDoze = mContext.getResources().getString(
                com.android.internal.R.string.config_dozeDoubleTapSensorType).isEmpty()
                && Settings.Secure.getIntForUser(cr, Settings.Secure.DOUBLE_TAP_TO_WAKE,
                        0, UserHandle.USER_CURRENT) == 1
                && Settings.System.getIntForUser(cr, Settings.System.DOZE_TRIGGER_DOUBLETAP,
                        0, UserHandle.USER_CURRENT) == 1;
        mSnapshot = new GestureSettingsSnapshot(master, haptic, proximity, doubleTapToDoze, actions);
    }

    private void postGesture(Runnable action, Sensor pocket, Sensor proximity) {
        mGestureWakeLock.acquire(WAKELOCK_TIMEOUT_MS);
        mHandler.post(() -> {
            if (mPendingCheck != null) {
                mPendingCheck.finish(false);
            }
            mPendingCheck = new ProximityCheck(action);
            mPendingCheck.start(pocket, proximity);
        });
    }

    // All callbacks run on mHandler. Either sensor can veto a double tap. Sample in parallel
    // so an unavailable pocket sensor never adds a second timeout to the physical check.
    private final class ProximityCheck implements SensorEventListener, Runnable {
        private final Runnable mAction;
        private boolean mWaitingForPocket;
        private boolean mWaitingForProximity;

        ProximityCheck(Runnable action) {
            mAction = action;
        }

        void start(Sensor pocket, Sensor proximity) {
            mWaitingForPocket = register(pocket);
            mWaitingForProximity = register(proximity);
            if (mWaitingForPocket || mWaitingForProximity) {
                mHandler.postDelayed(this, PROXIMITY_TIMEOUT_MS);
            } else {
                finish(true);
            }
        }

        private boolean register(Sensor sensor) {
            if (sensor == null) {
                return false;
            }
            try {
                return mSensorManager.registerListener(this, sensor,
                        SensorManager.SENSOR_DELAY_FASTEST, mHandler);
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to register " + sensor.getStringType(), e);
                return false;
            }
        }

        @Override
        public void onSensorChanged(SensorEvent event) {
            if (mPendingCheck != this || event.values == null || event.values.length == 0
                    || !Float.isFinite(event.values[0])) {
                return;
            }
            final float threshold;
            if (event.sensor == mPocketSensor) {
                mWaitingForPocket = false;
                threshold = POCKET_THRESHOLD;
            } else {
                mWaitingForProximity = false;
                threshold = event.sensor.getMaximumRange();
            }
            if (event.values[0] < threshold) {
                Log.d(TAG, "Pocket check: covered by " + event.sensor.getStringType());
                finish(false);
            } else if (!mWaitingForPocket && !mWaitingForProximity) {
                finish(true);
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}

        @Override
        public void run() {
            // Keep the existing fail-open behavior when no sensor reports near in time.
            finish(true);
        }

        void finish(boolean allowed) {
            if (mPendingCheck != this) {
                return;
            }
            mPendingCheck = null;
            mHandler.removeCallbacks(this);
            try {
                if (mSensorManager != null) {
                    mSensorManager.unregisterListener(this);
                }
                if (allowed) {
                    mAction.run();
                }
            } finally {
                mGestureWakeLock.release();
            }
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
